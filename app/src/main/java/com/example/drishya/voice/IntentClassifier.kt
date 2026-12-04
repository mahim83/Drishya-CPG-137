package com.example.drishya.voice

import java.util.Locale

/**
 * Turns recognised speech into a command token. Pure Kotlin — no Context, no Android.
 *
 * It lived inside VoiceIntentManager, which needs a Context for its AudioManager, so it could
 * not be unit tested. The tests worked around that by keeping their own COPIES of the regexes,
 * which is worse than no tests: the copies drifted, and a suite that only tests its own
 * mirrors passes just as happily while production is broken. Everything here is reachable
 * from a plain JVM test now, and VoiceIntentManager delegates to it.
 *
 * Two layers:
 *
 *  - [classify] is stateless and matches the fixed vocabulary. Order matters throughout and
 *    is commented where it is load-bearing.
 *  - [classifyInState] reads the same text in the light of what the conversation is doing,
 *    so a bare place name answers a question instead of falling off the end as UNKNOWN.
 */
object IntentClassifier {

    // ── Tokens carrying a payload ──

    /** A real-world destination the indoor map didn't recognise: "PLACE_QUERY:pharmacy". */
    const val PLACE_QUERY_PREFIX = "PLACE_QUERY:"

    /** A place the user just named while recording: "MARK_PLACE:Kitchen". */
    const val MARK_PLACE_PREFIX = "MARK_PLACE:"

    /** A 1-based position into a spoken list of results: "PICK_RESULT:2". */
    const val PICK_RESULT_PREFIX = "PICK_RESULT:"

    /** Asked to navigate without saying where. The caller asks "Where would you like to go?" */
    const val NAVIGATE_NO_TARGET = "NAVIGATE_NO_TARGET"

    /** Nothing matched. */
    const val UNKNOWN = "UNKNOWN"

    /** A general question for the AI assistant; the payload is the question as spoken. */
    const val ASK_PREFIX = "ASK:"

    /** Results meaning "nothing usable yet" — worth retrying against other ASR hypotheses. */
    val UNRESOLVED_TOKENS = setOf(UNKNOWN, "NO_WAKE_WORD", "NO_INPUT")

    /** Tokens accepted without the wake word while a recording is running. */
    val MAPPING_TOKENS = setOf(
        "FINISH_MAPPING", "CANCEL_MAPPING", "MAPPING_STATUS", "UNDO_CANCEL_MAPPING",
        "MAPPING_COMMAND_UNCLEAR"
    )

    /**
     * Commands that must work from ANY state and can never be swallowed by a conversational
     * reading of the text. "Stop" said mid-question is still stop.
     */
    val GLOBAL_CONTROL_TOKENS = setOf(
        "STOP", "REPEAT", "PAUSE_LISTENING", "RESUME_LISTENING",
        "MUTE_OBJECTS", "UNMUTE_OBJECTS", "FINISH_MAPPING", "CANCEL_MAPPING"
    )

    /**
     * Every token [classify] can return that is a COMMAND rather than a place.
     *
     * Written out in full deliberately: this is the list [isDestination] inverts, so a token
     * missing from here is treated as somewhere to walk to. Adding a new command means adding
     * it here, and forgetting to would turn it into a destination during a map recording.
     */
    val COMMAND_TOKENS = setOf(
        UNKNOWN, NAVIGATE_NO_TARGET,
        "MAPPING_STATUS", "START_MAPPING", "FINISH_MAPPING", "CANCEL_MAPPING",
        "UNDO_CANCEL_MAPPING", "MAPPING_COMMAND_UNCLEAR",
        "NEXT_OPTION", "NEXT_TURN", "FACING", "NEARBY",
        "MAP_RECENTER", "MAP_ZOOM_IN", "MAP_ZOOM_OUT",
        "MODE_AUTO", "MODE_OUTDOOR", "MODE_INDOOR",
        "MUTE_OBJECTS", "UNMUTE_OBJECTS",
        "PAUSE_LISTENING", "RESUME_LISTENING",
        "STOP", "REPEAT", "WHO_IS_THERE", "HOW_FAR", "WHERE_AM_I",
        "READ_TEXT", "WHAT_IS_IN_FRONT", "DESCRIBE_SCENE",
        "NO_INPUT", "SPEECH_ERROR", "NO_WAKE_WORD", "WAKE_WORD_ONLY",
        "SUPERSEDED", "CANCELLED"
    )

    // ── Wake word ───────────────────────────────────────────────────────────────────

    /**
     * True if the text plausibly contains the wake word, "Jarvis".
     *
     * The wake word was "Drishya" until the field logs showed the recogniser couldn't write
     * the name down at all (see CLAUDE.md). The on-device wake-word engine now listens for
     * "Hey Jarvis", and these recogniser paths (command sessions, map recording, the
     * fallback loop) must agree with it — so "Drishya" no longer wakes anything.
     */
    fun containsWakeWord(text: String): Boolean {
        val up = text.uppercase(Locale.US)
        if (up.contains("JARVIS")) return true
        return up.split(Regex("[^A-Z]+")).filter { it.length >= 5 }.any { isWakeToken(it) }
    }

    /**
     * The phrase after the wake word — the actual command — or "" if none follows.
     *
     * The ORIGINAL casing is kept. The old version uppercased the text before splitting and
     * returned the uppercased remainder, which quietly defeated the one thing the place
     * extractor takes care to preserve: "hey Drishya navigate to Connaught Place" reached
     * Places as "CONNAUGHT PLACE", against which it matches noticeably worse.
     */
    fun stripWakeWord(text: String): String {
        val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        val idx = words.indexOfFirst { isWakeToken(it.uppercase(Locale.US)) }
        if (idx < 0) return "" // matched only as a glued substring ("HEYJARVIS")
        return words.drop(idx + 1)
            .filter { it.uppercase(Locale.US).trim('.', ',', '!', '?') !in WAKE_TRAILERS }
            .joinToString(" ")
            .trim()
    }

    /**
     * True when a single word is plausibly "Jarvis".
     *
     * The tolerance was edit distance 1, chosen because 2 lets in KRISHNA and TRISHNA and
     * every false wake answers "Yes?" out of nowhere. But a MISSED wake is the worse failure:
     * a false one costs a syllable of annoyance, while a missed one makes the app appear
     * broken, and the field report is that it "randomly stops responding".
     *
     * So the tolerance is 2 — with the handful of genuinely confusable names named
     * explicitly. Blocking three known words is a far better trade than refusing every
     * two-character mishear of a name this recogniser mangles constantly.
     */
    private fun isWakeToken(raw: String): Boolean {
        val w = raw.trim('.', ',', '!', '?', '"')
        if (w.contains("JARVIS")) return true
        if (w in WAKE_VARIANTS) return true
        if (w in NOT_THE_WAKE_WORD) return false
        // One edit only: "Jarvis" is six letters, and two edits reach TRAVIS, DAVIS, HARVIS.
        return w.length >= 5 && editDistance(w, "JARVIS") <= 1
    }

    /**
     * A looser second look, used only once [containsWakeWord] has already said no.
     *
     * [isWakeToken] has to be strict because it fires on any word anywhere in the sentence,
     * where a wide tolerance would answer "Yes?" at overheard conversation all day. But a
     * GREETING pins the phrase down: "hey <something-like-Drishya>" is somebody talking to
     * the phone, not about it, so the name itself can be allowed to be more mangled — which
     * is what the recogniser does to it constantly.
     *
     * The known-confusable names are still refused, so "hey Krishna" stays ignored.
     */
    fun looksLikeWakeAttempt(text: String): Boolean {
        val words = text.uppercase(Locale.US)
            .split(Regex("[^A-Z]+"))
            .filter { it.isNotBlank() }
        val greeting = words.indexOfFirst { it in WAKE_GREETINGS }
        if (greeting < 0 || greeting == words.lastIndex) return false
        val candidate = words[greeting + 1]
        // "Drishya" is seven letters, and three edits of a SHORT word is a different word
        // entirely — at four or five characters this reached PRIYA, RIYA, DIVYA and ISHA,
        // which is a stranger's name being answered by the phone. Genuine short mishears
        // ("drish", "rishya") already pass the substring test in [isWakeToken] before this.
        if (candidate.length < 5) return false
        if (candidate in NOT_THE_WAKE_WORD) return false
        return editDistance(candidate, "JARVIS") <= 2
    }

    /**
     * Full resolution of one recognised phrase into a delivery token.
     *
     * [requireWakeWord] gates on the user having addressed us. [mappingMode] lets marking
     * commands through without it — during a recording the user is doing nothing else, and
     * demanding "Hey Drishya" at every doorway doubled the time to mark a room.
     * [followUpOpen] does the same for a conversation already in progress.
     */
    fun resolveToken(
        rawText: String,
        requireWakeWord: Boolean,
        mappingMode: Boolean = false,
        followUpOpen: Boolean = false,
        state: ConversationState = ConversationState.IDLE,
        destinationResolver: ((String) -> String?)? = null
    ): String {
        if (!requireWakeWord) {
            // A command session (after "Yes?" or a button press) does not NEED the name —
            // but people say it anyway, especially when unsure they were heard. Read as
            // noise, a repeated "hey Drishya" got "Sorry, say that again" (field log).
            if (containsWakeWord(rawText)) {
                val rest = stripWakeWord(rawText)
                if (rest.isBlank()) return "WAKE_WORD_ONLY"
                return classifyInState(rest, state, destinationResolver)
            }
            return classifyInState(rawText, state, destinationResolver)
        }

        if (!containsWakeWord(rawText)) {
            if (mappingMode) {
                val token = classify(rawText, destinationResolver)
                if (token.startsWith(MARK_PLACE_PREFIX) || token in MAPPING_TOKENS) return token
                misheardMarkName(rawText)?.let { return "$MARK_PLACE_PREFIX$it" }
            }
            if (followUpOpen) {
                val token = classifyInState(rawText, state, destinationResolver)
                if (token != UNKNOWN) return token
            }
            // ── Second look before giving up in silence ──
            //
            // The strict gate above answers nothing when it misses, and a miss is invisible:
            // the user called the app by name and it simply sat there, which is the whole
            // of "it randomly stops responding". A greeting followed by a near-miss of the
            // name is somebody addressing the phone, so answer it instead of ignoring it.
            if (looksLikeWakeAttempt(rawText)) return "WAKE_WORD_ONLY"
            return "NO_WAKE_WORD"
        }

        val remainder = stripWakeWord(rawText)
        if (remainder.isBlank()) return "WAKE_WORD_ONLY"
        val classified = classifyInState(remainder, state, destinationResolver)
        // Addressed us but the command was unintelligible — prompt rather than ignore.
        return if (classified == UNKNOWN) "WAKE_WORD_ONLY" else classified
    }

    // ── State-aware reading ─────────────────────────────────────────────────────────

    /**
     * Reads [text] in the light of [state].
     *
     * The fixed vocabulary is tried first in every state, so a control command is never
     * captured by a conversational reading — someone who says "stop" while being asked where
     * they want to go means stop, and a design where the answer slot swallows it would be
     * dangerous as well as annoying.
     *
     * Only when nothing matched does the state get to reinterpret the leftovers.
     */
    fun classifyInState(
        text: String,
        state: ConversationState,
        destinationResolver: ((String) -> String?)? = null
    ): String {
        val direct = classify(text, destinationResolver)

        // A bare room name during a recording is NOT a mark any more — marking takes the
        // word "mark" (see the MAPPING branch below). It is not a route either: the service
        // refuses to start one mid-recording and answers with how to mark or how to finish,
        // which is the guidance the user actually needs at that moment.

        if (direct != UNKNOWN) return direct

        val cleaned = text.trim().trim('.', ',', '?', '!')
        if (cleaned.length < MIN_PLACE_QUERY_LENGTH) return UNKNOWN

        return when (state) {
            // The question was asked. Whatever comes back that isn't a known command is the
            // answer to it — that is what asking a question means.
            ConversationState.WAITING_FOR_DESTINATION,
            ConversationState.ASKING_DESTINATION,
            ConversationState.DESTINATION_SELECTION ->
                if (looksLikeFiller(cleaned)) UNKNOWN else "$PLACE_QUERY_PREFIX$cleaned"

            // ── Marking takes the word "mark". Nothing else writes to the map ──
            //
            // This used to name ANYTHING it could not otherwise place, so that a user
            // walking their home could just say "kitchen". The cost was that every
            // misheard command, and every stray sentence picked up without a wake word,
            // was recorded as a room. "Save mapping" became a place called "save mapping",
            // and — standing where they had just marked the bedroom — the recorder matched
            // that position to the existing node and replied "Back at bedroom, loop
            // closed". So the walk sounded saved while it was still running, and the map
            // filled up with rooms nobody had named.
            //
            // A keyword costs one word per room and makes the failure impossible: speech
            // that was not clearly a mark is now never written to the map at all.
            ConversationState.MAPPING -> when {
                looksLikeFiller(cleaned) -> UNKNOWN

                // Carried a recording word but did not resolve — a command we misheard.
                // Say so, because guessing between saving and discarding is not safe.
                MAPPING_COMMAND_WORD_PATTERN.containsMatchIn(cleaned.uppercase(Locale.US)) ->
                    "MAPPING_COMMAND_UNCLEAR"

                else -> UNKNOWN
            }

            else -> UNKNOWN
        }
    }

    /**
     * Hesitation and acknowledgement noises. Treating "um" or "okay" as a destination sends
     * a blind person walking toward a place-search result for the word "um".
     */
    private fun looksLikeFiller(text: String): Boolean {
        val up = text.uppercase(Locale.US).trim()
        return up in FILLER_WORDS || up.split(Regex("\\s+")).all { it in FILLER_WORDS }
    }

    /**
     * True when [token] would send the user walking somewhere.
     *
     * Defined as "not one of the known commands", because destinations are open-ended: the
     * indoor map's resolver returns arbitrary node ids for rooms in a user-recorded map, and
     * those can never be listed here. The commands can be, so those are what get written down.
     */
    fun isDestination(token: String): Boolean {
        if (token.startsWith(PLACE_QUERY_PREFIX)) return true
        if (token.startsWith(ASK_PREFIX)) return false
        if (token.startsWith(MARK_PLACE_PREFIX) || token.startsWith(PICK_RESULT_PREFIX)) return false
        return token !in COMMAND_TOKENS
    }


    // ── The fixed vocabulary ────────────────────────────────────────────────────────

    /**
     * Classifies [text] against the fixed command vocabulary, stateless.
     *
     * Ordering rules that are load-bearing, each from a real misfire:
     *  - mapping commands first, so "mark kitchen" records rather than navigates;
     *  - control intents before destinations, so "stop going to the washroom" cancels;
     *  - specific rooms before the broad EXIT words, and EXIT matched as whole words —
     *    "route to washroom" used to match EXIT because "route" contains "out".
     */
    fun classify(text: String, destinationResolver: ((String) -> String?)? = null): String {
        val upper = text.uppercase(Locale.US).trim()

        // ── Map recording ──
        // Before START, so "am I mapping" doesn't start a recording it only asked about.
        if (MAPPING_STATUS_PATTERN.containsMatchIn(upper)) return "MAPPING_STATUS"
        if (START_MAPPING_PATTERN.containsMatchIn(upper)) return "START_MAPPING"
        if (FINISH_MAPPING_PATTERN.containsMatchIn(upper)) return "FINISH_MAPPING"
        if (CANCEL_MAPPING_PATTERN.containsMatchIn(upper)) return "CANCEL_MAPPING"

        // ── Stem fallback: the noun decides, the verb only has to start right ──
        //
        // The patterns above spell out whole words, so every form nobody thought to list
        // missed them: "saved mapping" and "saving mapping" were both answered with
        // "didn't catch that" while the walk stayed open. Enumerating inflections is a
        // losing game against a recogniser that returns whatever tense it likes.
        //
        // Once a recording word is present the phrase is already about the map, so a verb
        // that merely BEGINS with the right stem is enough to tell saving from discarding.
        // Matching stems against whole words, not raw substrings, keeps "friend" out of
        // "end" and "respond" out of "done".
        val mappingWords = upper.split(Regex("[^A-Z]+")).filter { it.isNotBlank() }
        if (hasMappingNoun(upper, mappingWords)) {
            val words = mappingWords
            // Finish first, matching the rule above it: anything meaning "I'm done" saves,
            // and only an explicitly destructive word throws the walk away.
            if (words.any { w -> FINISH_STEMS.any { w.startsWith(it) } }) return "FINISH_MAPPING"
            if (words.any { w -> CANCEL_STEMS.any { w.startsWith(it) } }) return "CANCEL_MAPPING"

            // ── The noun survives transcription; the verb often does not ──
            //
            // Device logs show this recogniser returning Hindi transliteration for English
            // speech. "Mapping" comes back intact because it is used as a loanword, but the
            // verb in front of it does not, so "finish mapping" arrived with a word no
            // spelling of FINISH matches and was answered "didn't catch that" — over and
            // over, until a lucky pass transcribed cleanly. That is the reported "after
            // many says it records".
            //
            // So the verb is matched the way the wake word already is: fuzzily. Only
            // toward FINISH, never toward discarding — mishearing a save costs a map that
            // can be deleted, mishearing a discard costs a walk that must be redone.
            if (words.any { w -> FINISH_VERBS.any { editDistance(w, it) <= 2 } }) {
                return "FINISH_MAPPING"
            }

            // No verb, no decision. An earlier version treated any SHORT phrase containing
            // a map word as "finish", which swallowed its own neighbours: "recenter the
            // map", "stairs mapping" (the misheard START), "restore the recording" and
            // "walk to hospital" all became requests to save. A recording word alone says
            // the topic, never the intent — so fall through and let the patterns below,
            // and the mishear rescue after them, have their turn.
        }
        if (UNDO_CANCEL_PATTERN.containsMatchIn(upper)) return "UNDO_CANCEL_MAPPING"

        // ── Mishear rescue ──
        //
        // The recogniser hears "start mapping" as "stairs mapping" often enough that the
        // field reported being guided to a staircase by it. The noun settles it: nobody asks
        // to walk to a room called "stairs mapping", and "mapping"/"recording" appear in no
        // other kind of request. Deliberately placed AFTER the finish and discard checks, so
        // a mangled destructive command can never be rescued into starting something.
        if (MAPPING_NOUN_PATTERN.containsMatchIn(upper)) {
            val leadWord = upper.split(Regex("[^A-Z]+")).firstOrNull { it.length >= 4 }
            if (leadWord != null && START_VERBS.any { editDistance(leadWord, it) <= 2 }) {
                return "START_MAPPING"
            }
        }

        extractMarkName(upper, text)?.let { return "$MARK_PLACE_PREFIX$it" }

        // "the second one" — before everything else, because "number two" is meaningless as
        // a destination and would otherwise be looked up as a place called "two".
        extractResultChoice(upper)?.let { return "$PICK_RESULT_PREFIX$it" }

        val shortRequest = upper.split(' ').count { it.isNotBlank() } <= MAX_SCENE_REQUEST_WORDS
        val exact = when {
            // First: "describe what's around me" asks for a picture of the SCENE, and would
            // otherwise be taken by NEARBY ("what's around") as a request for nearby places.
            shortRequest && SCENE_PATTERN.containsMatchIn(upper) -> "DESCRIBE_SCENE"
            // "next option" is about the destination, so before NEXT_TURN's "what's next".
            NEXT_OPTION_PATTERN.containsMatchIn(upper) -> "NEXT_OPTION"
            NEXT_TURN_PATTERN.containsMatchIn(upper) -> "NEXT_TURN"
            FACING_PATTERN.containsMatchIn(upper) -> "FACING"
            NEARBY_PATTERN.containsMatchIn(upper) -> "NEARBY"
            MAP_RECENTER_PATTERN.containsMatchIn(upper) -> "MAP_RECENTER"
            MAP_ZOOM_IN_PATTERN.containsMatchIn(upper) -> "MAP_ZOOM_IN"
            MAP_ZOOM_OUT_PATTERN.containsMatchIn(upper) -> "MAP_ZOOM_OUT"
            // Environment override, early: "I'm outside" pins the mode rather than being
            // taken for a destination named "outside".
            AUTO_MODE_PATTERN.containsMatchIn(upper) -> "MODE_AUTO"
            OUTDOOR_MODE_PATTERN.containsMatchIn(upper) -> "MODE_OUTDOOR"
            INDOOR_MODE_PATTERN.containsMatchIn(upper) -> "MODE_INDOOR"
            // Before PAUSE_LISTENING and STOP: "stop object detection" silences the object
            // lane, not the microphone and not the route.
            UNMUTE_OBJECTS_PATTERN.containsMatchIn(upper) -> "UNMUTE_OBJECTS"
            MUTE_OBJECTS_PATTERN.containsMatchIn(upper) -> "MUTE_OBJECTS"
            // Before STOP, so "stop listening" silences the mic instead of the route.
            PAUSE_LISTEN_PATTERN.containsMatchIn(upper) -> "PAUSE_LISTENING"
            RESUME_LISTEN_PATTERN.containsMatchIn(upper) -> "RESUME_LISTENING"
            STOP_PATTERN.containsMatchIn(upper) -> "STOP"
            REPEAT_PATTERN.containsMatchIn(upper) -> "REPEAT"
            // Before WHERE/FRONT: "who is in front" is a face question, not a location one.
            WHO_PATTERN.containsMatchIn(upper) -> "WHO_IS_THERE"
            // Distance first: "how far am I" is about the route, not the address.
            DISTANCE_PATTERN.containsMatchIn(upper) -> "HOW_FAR"
            LOCATION_PATTERN.containsMatchIn(upper) -> "WHERE_AM_I"
            upper.contains("STAIR") -> "STAIRS"
            WASHROOM_PATTERN.containsMatchIn(upper) -> "WASHROOM"
            upper.contains("DRAWING") -> "DRAWING_ROOM"
            BEDROOM_PATTERN.containsMatchIn(upper) -> "SLEEPING_ROOM"
            upper.contains("GARDEN") -> "GARDEN"
            // ── READ before EXIT, for the same reason rooms come before it ──
            //
            // EXIT is the broadest pattern here — bare OUT and LEAVE — and it was winning
            // against a command that shares a word with it: "read it OUT" classified as
            // EXIT and started walking the user to the door instead of reading the sign in
            // front of them. Reading is explicit and specific; the exit words are a
            // catch-all, so they go last.
            READ_TEXT_PATTERN.containsMatchIn(upper) -> "READ_TEXT"
            EXIT_PATTERN.containsMatchIn(upper) -> "EXIT"
            shortRequest && IN_FRONT_PATTERN.containsMatchIn(upper) -> "WHAT_IS_IN_FRONT"
            else -> null
        }
        if (exact != null) return exact

        destinationResolver?.invoke(upper)?.let { return it }
        fuzzyDestination(upper)?.let { return it }

        // "take me to the pharmacy" — a real-world place for the caller to look up.
        extractPlaceQuery(upper, text)?.let { return "$PLACE_QUERY_PREFIX$it" }

        // The intent to travel is clear but the destination is not — either the phrase is
        // inherently open ("navigate"), or a "take me to" arrived with its object garbled
        // or missing. Answering "I did not understand" to this was the single most confusing
        // thing the old pipeline did, because the user HAD been understood; they just hadn't
        // finished. The right response is a question, and the caller asks one.
        if (NAVIGATE_BARE_PATTERN.containsMatchIn(upper) ||
            NAVIGATE_TO_PATTERN.containsMatchIn(upper)
        ) {
            return NAVIGATE_NO_TARGET
        }

        // Nothing above claimed it. A question of three words or more is for the assistant:
        // "who won the match", "what's the news today", "tell me a joke".
        val words = upper.split(' ').count { it.isNotBlank() }
        if (words >= 3 && QUESTION_PATTERN.containsMatchIn(upper)) return "$ASK_PREFIX${text.trim()}"

        return UNKNOWN
    }

    /**
     * Reads "the second one" / "number 2" as a list position.
     *
     * Deliberately narrow: a bare "two" is far more likely to be a mishear or part of a place
     * name than a selection, so a positional word must be present. Silently picking the wrong
     * destination is worse than asking again.
     */
    private fun extractResultChoice(upper: String): Int? {
        val match = RESULT_CHOICE_PATTERN.find(upper) ?: return null
        val token = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
        return token.toIntOrNull() ?: ORDINALS[token]
    }

    /**
     * Recording only: "mark" with its first sound clipped. The mic reopens after each
     * confirmation, and a user who starts speaking a moment too early loses the "m" — the
     * recogniser returned "Ark kitchen" and the mark was dropped (field log, 4 Dec 2026).
     * Only at the very start of the phrase, and only during a recording (the caller checks),
     * so "mart" or "bark" in ordinary speech can never add a place.
     */
    internal fun misheardMarkName(text: String): String? {
        val match = MISHEARD_MARK.find(text) ?: return null
        var name = match.groupValues[2].trim().trim('.', ',', '?', '!')
        for (filler in MARK_FILLERS) {
            if (name.uppercase(Locale.US).startsWith(filler)) name = name.substring(filler.length).trim()
        }
        if (MAPPING_COMMAND_WORD_PATTERN.containsMatchIn(name.uppercase(Locale.US))) return null
        return name.takeIf { it.length >= MIN_PLACE_QUERY_LENGTH }
    }

    private val MISHEARD_MARK =
        Regex("^\\s*(ARK|MARG|MARC|MART|MAAK|MAK|MAC|BARK|MARKED|MARKS)\\s+(.+)$", RegexOption.IGNORE_CASE)

    /** Pulls the place name out of "mark this as the kitchen", preserving its casing. */
    private fun extractMarkName(upper: String, original: String): String? {
        val match = MARK_PLACE_PATTERN.find(upper) ?: return null
        val start = match.range.last + 1
        if (start >= original.length) return null
        var target = original.substring(start).trim().trim('.', ',', '?', '!')
        for (filler in MARK_FILLERS) {
            if (target.uppercase(Locale.US).startsWith(filler)) {
                target = target.substring(filler.length).trim()
            }
        }
        return target.takeIf { it.length >= MIN_PLACE_QUERY_LENGTH }
    }

    /**
     * Pulls the destination out of a navigation phrase, keeping the ORIGINAL casing —
     * place search works far better on "Connaught Place" than "CONNAUGHT PLACE".
     */
    private fun extractPlaceQuery(upper: String, original: String): String? {
        val match = NAVIGATE_TO_PATTERN.find(upper) ?: return null
        val start = match.range.last + 1
        if (start >= original.length) return null
        val target = original.substring(start).trim().trim('.', ',', '?', '!')
        val cleaned = target.removePrefix("the ").removePrefix("The ").trim()
        return cleaned.takeIf { it.length >= MIN_PLACE_QUERY_LENGTH }
    }

    /**
     * Word-by-word fuzzy match against room names, for the recogniser's near-misses
     * ("bassroom" → WASHROOM, "gordon" → GARDEN).
     *
     * Two guards, both added after "start" was being matched to STAIRS — a blind user asking
     * to start a recording was guided toward a staircase, which is a fall hazard rather than
     * merely a wrong answer:
     *
     *  1. COMMAND WORDS ARE NEVER DESTINATIONS. A verb the user says to control the app must
     *     never be reinterpreted as a place, however close it looks. This is a rule, not a
     *     threshold, because no distance is safe for a word that means something else.
     *  2. THE THRESHOLD SCALES WITH LENGTH. Two edits on a five-letter word changes 40% of
     *     it — "START" and "STAIRS" differ by exactly that, and so did anything else short.
     *     Longer words keep the looser bar, because that is where the recogniser's real
     *     mistakes live and where 2 edits still leaves the word recognisable.
     */
    private fun fuzzyDestination(upper: String): String? {
        val words = upper.split(Regex("[^A-Z]+")).filter { it.length >= 4 }
        for (word in words) {
            if (word in NEVER_A_DESTINATION) continue
            val allowedEdits = if (word.length >= FUZZY_LOOSE_MIN_LENGTH) 2 else 1
            for ((keyword, token) in FUZZY_KEYWORDS) {
                if (editDistance(word, keyword) <= allowedEdits) return token
            }
        }
        return null
    }

    fun editDistance(a: String, b: String): Int {
        if (kotlin.math.abs(a.length - b.length) > 2) return 3 // early out, can't be ≤ 2
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prevDiag = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                dp[j] = if (a[i - 1] == b[j - 1]) prevDiag
                else 1 + minOf(prevDiag, dp[j], dp[j - 1])
                prevDiag = temp
            }
        }
        return dp[b.length]
    }

    // ── Patterns ────────────────────────────────────────────────────────────────────
    //
    // NOTE on "\\b": these are Kotlin strings, where "\b" is the BACKSPACE character, not a
    // regex word boundary. Four patterns below (next option, and the three mode overrides)
    // were written with a single backslash and so required a literal backspace in the user's
    // speech — they could never match. The app was telling users "say, next option" for a
    // command that did not exist. Every boundary here is "\\b".

    private val NAVIGATE_TO_PATTERN =
        Regex("\\b(TAKE ME TO|NAVIGATE TO|GO TO|DIRECTIONS TO|WALK TO|HEAD TO|BRING ME TO|GUIDE ME TO)\\b")

    /** The intent to travel, with no destination attached. */
    private val NAVIGATE_BARE_PATTERN = Regex(
        "\\b(NAVIGATE|NAVIGATION|TAKE ME SOMEWHERE|GIVE ME DIRECTIONS|START NAVIGATION" +
            "|I WANT TO GO|LET'?S GO|GUIDE ME|WALK ME|DIRECTIONS)\\b"
    )

    /**
     * "RECORDING" was missing from the object group, so "start recording" — the phrasing the
     * app's own prompts invite — matched nothing here, fell through the whole table, and was
     * fuzzy-matched to STAIRS. The user was guided toward a staircase for asking to record a
     * map. See NEVER_A_DESTINATION for the other half of that fix.
     */
    private val START_MAPPING_PATTERN = Regex(
        "\\b((START|BEGIN|RECORD|CREATE) (A |THE )?(MAPPING|MAP|RECORDING)" +
            "|MAP THIS (PLACE|HOUSE|FLOOR|BUILDING)" +
            "|RECORD (THIS|MY) (PLACE|HOUSE|FLOOR|BUILDING|HOME|ROUTE))\\b"
    )

    private val MAPPING_STATUS_PATTERN = Regex(
        "\\b(AM I (RECORDING|MAPPING)|(MAPPING|RECORDING) STATUS" +
            "|ARE YOU (RECORDING|MAPPING)|IS (MAPPING|RECORDING) (ON|RUNNING)" +
            "|HOW MANY (PLACES|ROOMS|MARKS)|WHAT HAVE I (MARKED|RECORDED))\\b"
    )

    // Anything meaning "I'm done" SAVES, including "stop" — the word people reach for most
    // often. Throwing work away is reserved for words that say so explicitly, so the common
    // phrasing can never cost someone their walk.
    //
    // Inflections and determiners are accepted because leaving them out did not make the
    // command stricter — it made it FAIL INTO A MARK. "I finished mapping", "save my map"
    // and "save mappings" all missed this pattern, fell through to the recording's
    // name-anything fallback, and were recorded as a room; standing next to the place just
    // marked, that came back as "Back at bedroom, loop closed" while the walk stayed open.
    //
    // The determiner may only sit immediately before the noun, so "save this as the
    // bedroom" — a genuine mark — still cannot be read as a request to save the map.
    private val FINISH_MAPPING_PATTERN =
        Regex(
            "\\b(FINISH|FINISHED|STOP|END|SAVE|COMPLETE|COMPLETED|DONE)( WITH)?" +
                "( THE| MY| THIS| THAT)? (MAPPING|MAPPINGS|MAP|RECORDING|WALK)\\b"
        )

    /** The nouns that only ever appear in a map-recording request. */
    private val MAPPING_NOUN_PATTERN = Regex("\\b(MAPPING|RECORDING)\\b")

    /**
     * Every noun that can stand for "the map being recorded", for the stem fallback.
     *
     * WALK is absent on purpose. It reads as a map noun but is far more often a journey
     * ("walk to Apollo Pharmacy"), and including it turned those into requests to save the
     * map. The finish PATTERN above still accepts "finish my walk", where a finish verb
     * makes the meaning unambiguous.
     */
    private val MAPPING_NOUN_ANY_PATTERN =
        Regex("\\b(MAPPING|MAPPINGS|MAP|RECORDING|RECORDINGS)\\b")

    /** The nouns the fuzzy passes below compare against. */
    private val MAPPING_NOUNS = listOf("MAPPING", "RECORDING")

    /**
     * Is this phrase about the map being recorded?
     *
     * ── Why this is not just a word match ──
     *
     * Device logs of a real attempt: the user said "save mapping … stop mapping … finish
     * mapping" and the recogniser returned
     *
     *     "save my pink top Mein pink finish my ping"
     *
     * It SPLIT "mapping" into two words — "my ping", "my pink". No MAPPING token existed
     * anywhere in the text, so every check here failed and the phrase fell through to the
     * plain STOP pattern, which stops NAVIGATION rather than the recording. That is the
     * whole of "it only saves after saying it many times": it worked on the passes where
     * the recogniser happened to keep the word whole.
     *
     * So adjacent words are re-joined before comparing. "MY"+"PING" becomes MYPING, two
     * edits from MAPPING, and the command lands.
     */
    private fun hasMappingNoun(upper: String, words: List<String>): Boolean {
        if (MAPPING_NOUN_ANY_PATTERN.containsMatchIn(upper)) return true
        // One edit on a single word ("maping"). Deliberately not two — at two, MAKING
        // matches MAPPING and "making tea" would save somebody's half-walked map.
        if (words.any { w -> w.length >= 5 && MAPPING_NOUNS.any { editDistance(w, it) <= 1 } }) {
            return true
        }
        // Two edits on a re-joined pair, which is what the split above needs. The looser
        // tolerance is affordable here because a spurious pair must ALSO sit next to a
        // finish or discard verb before anything acts on it.
        return words.zipWithNext().any { (a, b) ->
            val joined = a + b
            joined.length >= 5 && MAPPING_NOUNS.any { editDistance(joined, it) <= 2 }
        }
    }

    /**
     * Verb stems meaning "I'm done — keep it", matched against the START of a word so
     * every tense is covered: SAV → save/saved/saving, COMPLET → complete/completed.
     */
    private val FINISH_STEMS = listOf("SAV", "FINISH", "STOP", "END", "COMPLET", "DONE")

    /** Verb stems meaning "throw it away". Only these are allowed to lose the walk. */
    private val CANCEL_STEMS =
        listOf("DISCARD", "CANCEL", "ABORT", "DELET", "FORGET", "THROW", "SCRAP")

    /**
     * Whole finish verbs, for the fuzzy pass. Short words are left out deliberately: at
     * edit distance 2, "END" matches almost anything of that length, and "DONE" reaches
     * GONE and PHONE.
     */
    private val FINISH_VERBS =
        listOf("FINISH", "FINISHED", "SAVE", "SAVED", "STOP", "COMPLETE")


    /** Verbs the mishear rescue will accept a garbled version of. */
    private val START_VERBS = listOf("START", "BEGIN", "RECORD", "CREATE")

    private val CANCEL_MAPPING_PATTERN =
        Regex(
            "\\b(DISCARD|CANCEL|ABORT|DELETE|FORGET)" +
                "( THE| MY| THIS| THAT)? (MAPPING|MAPPINGS|MAP|RECORDING|WALK)\\b"
        )

    /**
     * Words that belong to a map-recording COMMAND and never to a room.
     *
     * Nobody names a room "mapping" or "recording", so a phrase carrying one of these is a
     * command we failed to parse — not a place. See the guard in [classifyInState].
     */
    private val MAPPING_COMMAND_WORD_PATTERN =
        Regex("\\b(MAPPING|MAPPINGS|RECORDING|RECORDINGS)\\b")

    private val UNDO_CANCEL_PATTERN =
        Regex("\\b(UNDO|RESTORE (THE )?(RECORDING|MAP)|BRING (IT|THAT) BACK)\\b")

    private val MARK_PLACE_PATTERN =
        Regex("\\b(MARK|THIS IS|SAVE THIS AS|CALL THIS|NAME THIS|ADD PLACE)\\b")

    private val MARK_FILLERS = listOf("THIS AS THE ", "THIS AS ", "AS THE ", "AS ", "THE ", "A ")

    private val NEXT_TURN_PATTERN = Regex(
        "\\b(NEXT (TURN|DIRECTION|STEP|INSTRUCTION)|WHAT'?S NEXT" +
            "|WHAT DO I DO( NOW)?|WHICH WAY (DO I GO|NOW))\\b"
    )

    private val FACING_PATTERN = Regex(
        "\\b((WHICH|WHAT) (WAY|DIRECTION) (AM I|IM) FACING|WHICH WAY AM I POINTING" +
            "|WHAT'?S MY (HEADING|DIRECTION)|AM I FACING)\\b"
    )

    private val NEARBY_PATTERN = Regex(
        "\\b(WHAT'?S (NEARBY|AROUND|CLOSE BY)|WHAT IS (NEARBY|AROUND)" +
            "|(ANYTHING|PLACES) (NEARBY|AROUND))\\b"
    )

    private val MAP_RECENTER_PATTERN =
        Regex("\\b((RE)?C[EN]NT(ER|RE) (THE )?MAP|CENTRE ON ME|CENTER ON ME|FOLLOW ME)\\b")
    private val MAP_ZOOM_IN_PATTERN = Regex("\\bZOOM IN\\b")
    private val MAP_ZOOM_OUT_PATTERN = Regex("\\bZOOM OUT\\b")

    private val NEXT_OPTION_PATTERN = Regex(
        "\\b(NEXT (OPTION|ONE|PLACE|RESULT)|ANOTHER (ONE|PLACE)" +
            "|NOT (THAT|THIS) ONE|DIFFERENT (ONE|PLACE)|SOMEWHERE ELSE)\\b"
    )

    private val OUTDOOR_MODE_PATTERN =
        Regex("\\b((I'?M |I AM )?(OUTSIDE|OUTDOORS)|OUTDOOR MODE|GO OUTDOOR)\\b")
    private val INDOOR_MODE_PATTERN =
        Regex("\\b((I'?M |I AM )?(INSIDE|INDOORS)|INDOOR MODE|GO INDOOR)\\b")
    private val AUTO_MODE_PATTERN =
        Regex("\\b(AUTO(MATIC)? MODE|DETECT (MODE|AUTOMATICALLY))\\b")

    private val RESULT_CHOICE_PATTERN by lazy {
        val ordinalAlternation = ORDINALS.keys.joinToString("|")
        Regex(
            "\\b(?:NUMBER|OPTION|RESULT|CHOICE)\\s+(\\d+|$ordinalAlternation)\\b" +
                "|\\bTHE\\s+($ordinalAlternation)\\s+ONE\\b"
        )
    }

    private val ORDINALS = mapOf(
        "FIRST" to 1, "SECOND" to 2, "THIRD" to 3, "FOURTH" to 4, "FIFTH" to 5,
        "ONE" to 1, "TWO" to 2, "THREE" to 3, "FOUR" to 4, "FIVE" to 5
    )

    private val EXIT_PATTERN = Regex("\\b(EXIT|OUT|LEAVE)\\b")

    // "never mind", "shut up", "forget it" — all of them mean stop, and a user who has to
    // remember which synonym the app accepts does not have a working stop command.
    private val STOP_PATTERN = Regex(
        "\\b(STOP|CANCEL|HALT|ABORT|NEVER MIND|NEVERMIND|SHUT UP|BE QUIET" +
            "|FORGET IT|GO BACK|END NAVIGATION)\\b"
    )

    private val REPEAT_PATTERN = Regex(
        "\\b(REPEAT|AGAIN|SAY THAT AGAIN|WHAT DID YOU SAY|COME AGAIN|PARDON)\\b"
    )

    /**
     * "Who is HERE" — a face question about the user's surroundings. Narrowed from any
     * "who": with a general assistant, "who is the prime minister" is a question for it,
     * not a request to look for faces.
     */
    private val WHO_PATTERN = Regex(
        "\\bWHO('?S| IS| ARE)?\\s+(THERE|HERE|AROUND|IN FRONT|NEAR|NEARBY|AHEAD|COMING|APPROACHING" +
            "|WITH ME|BESIDE ME|NEXT TO ME|THIS|THAT|IN THE ROOM)\\b|^WHO('?S)?\\s*\\??$"
    )

    /**
     * Shaped like a question (or a request for knowledge) and long enough to be one. Checked
     * LAST, after every command and destination, so "where am I" / "how far" / "where is the
     * washroom" keep their meaning and only what nothing else claimed goes to the assistant.
     *
     * Requests for knowledge don't always start with "tell ME": the field log has "tell
     * something about India and Pakistan war" (and, said again, "something about India and
     * Pakistan war") both heard word-perfect and both answered "Sorry, say that again". So
     * any "tell …", "something about …", "information about/on …" and "let me know …" counts.
     */
    private val QUESTION_PATTERN = Regex(
        "^(WHAT|WHAT'?S|WHO|WHO'?S|WHOSE|WHEN|WHERE|WHERE'?S|WHY|HOW|HOW'?S|WHICH|IS|ARE|CAN|COULD" +
            "|DO|DOES|DID|WILL|WOULD|SHOULD|TELL|EXPLAIN|DEFINE|ASK|SEARCH|GIVE ME|I WANT TO KNOW" +
            "|LET ME KNOW|(?:SAY |TELL ME )?SOMETHING ABOUT|(?:SOME |MORE )?INFO(?:RMATION)? (?:ABOUT|ON)" +
            "|FACTS ABOUT|DETAILS (?:ABOUT|OF|ON))\\b"
    )

    /**
     * "How far is it?" — about progress along the route.
     *
     * A bare "WHERE" used to be enough, which meant "where are the stairs" was answered with
     * the distance to the current destination instead of routing to the stairs. Asking where
     * something IS is a destination request and falls through to the room matching below.
     */
    private val DISTANCE_PATTERN = Regex(
        "\\b(HOW FAR|HOW LONG|HOW MUCH (FURTHER|FARTHER|LONGER)|REMAINING" +
            "|DISTANCE (LEFT|REMAINING|TO GO)|TIME (LEFT|REMAINING))\\b"
    )

    /**
     * "Where am I?" — about the user's own position in the world.
     *
     * These two were the same token, and the answer was written for the route: asked where
     * they were while not navigating, the app said "no navigation is active". That is not an
     * answer to the question. It is the question a lost person asks, the phone knows the
     * answer to within a few metres, and it was refusing to say it.
     */
    private val LOCATION_PATTERN = Regex(
        "\\b(WHERE (AM I|ARE WE|WE ARE|I AM)|WHAT'?S MY LOCATION|MY LOCATION" +
            "|CURRENT LOCATION|WHERE IS THIS|WHAT (PLACE|AREA) IS THIS" +
            "|WHICH (PLACE|AREA) AM I|WHAT'?S (MY )?ADDRESS|LOCATE ME)\\b"
    )

    private val WASHROOM_PATTERN = Regex("\\b(WASHROOM|TOILET|BATHROOM|RESTROOM|LOO)\\b")
    private val BEDROOM_PATTERN = Regex("\\b(SLEEP|BEDROOM|BED ROOM)\\b")

    private val READ_TEXT_PATTERN = Regex(
        "\\b(READ|TEXT|OCR|SIGN|WHAT DOES (THIS|IT) SAY" +
            // "what's written" was accepted but "what is written" was not — the same
            // request, spoken the way people actually finish the words.
            "|WHAT('?S| IS| WAS) WRITTEN|WRITTEN (HERE|THERE))\\b"
    )

    /**
     * An actual REQUEST about what's ahead — not any sentence containing "front", "object"
     * or "detect". The single-keyword version started AI scene descriptions from overheard
     * conversation ("…kuchh book detect ho jaaye", "object detection") — field log, 29 Nov.
     */
    private val IN_FRONT_PATTERN = Regex(
        // "front of me" on its own is "what's in front of me" with the start clipped (field
        // log, Dec 2026). Anchored to the whole phrase, so conversation can't trigger it.
        // The opening "what" is the word most often clipped: "object is in front of me",
        // "objectives in front of me" (field log, 4 Dec 2026). So any SHORT request (the
        // caller checks) about what is "in front of me" counts, with or without it.
        "\\bIN FRONT OF ME\\b|^\\s*FRONT OF ME\\b|" +
        // Asking for OBJECTS by name — answered on the phone by the object model, while
        // anything with SCENE in it is matched earlier and goes to the AI description.
        "\\bWHAT OBJECTS?\\b|\\bDETECT (THE )?OBJECTS?\\b" +
        "|\\bOBJECT(S|IVES)? (IS |ARE )?(IN FRONT|AROUND|NEAR ME|AHEAD|HERE)\\b|" +
        "\\b(WHAT'?S|WHAT IS|ANYTHING|ANY)\\b.*\\b(IN FRONT|AHEAD)\\b" +
            "|\\bANY (OBSTACLES?|OBJECTS?)\\b|\\bWHAT'?S THERE\\b|\\bCHECK (FOR )?(OBSTACLES|AHEAD)\\b"
    )

    /**
     * Scene questions are short. A long sentence that happens to contain one of their words
     * is conversation, and describing the scene costs an AI call and a minute of speech.
     */
    private const val MAX_SCENE_REQUEST_WORDS = 10

    /**
     * A full description of what the camera sees, Seeing-AI style — not the object list.
     * "Describe" lives here now rather than in IN_FRONT_PATTERN: someone asking to have
     * something described wants sentences, not a label and a distance.
     */
    private val SCENE_PATTERN = Regex(
        "\\b(SCENE|SURROUNDINGS?|DESCRIBE|WHAT (DO|CAN) YOU SEE|WHAT AM I (LOOKING|POINTING) AT" +
            "|LOOK AROUND)\\b"
    )

    private val PAUSE_LISTEN_PATTERN =
        Regex("\\b((STOP|PAUSE|QUIT) LISTENING|GO TO SLEEP|SLEEP MODE|STOP HEARING|MUTE)\\b")
    private val RESUME_LISTEN_PATTERN =
        Regex("\\b((START|RESUME|KEEP) LISTENING|WAKE UP|LISTEN TO ME|UNMUTE)\\b")

    // Silences the OBJECT lane only — mic, route guidance and face announcements keep
    // working. Phrased broadly because this is what a user says when the app is annoying
    // them, and it has to work the first time they ask.
    private val MUTE_OBJECTS_PATTERN = Regex(
        "\\b((STOP|DON'?T|DO NOT|NO MORE|QUIET|SILENCE|DISABLE|TURN OFF)\\s+" +
            "(\\w+\\s+){0,3}(OBJECT|OBSTACLE|DETECTION|ALERTS?|WARNINGS?)" +
            "|(OBJECT|OBSTACLE)\\s+(DETECTION|ALERTS?)\\s+OFF" +
            "|STOP (TELLING|SAYING) ME)\\b"
    )
    private val UNMUTE_OBJECTS_PATTERN = Regex(
        "\\b((START|ENABLE|TURN ON|RESUME)\\s+(\\w+\\s+){0,3}" +
            "(OBJECT|OBSTACLE|DETECTION|ALERTS?|WARNINGS?)" +
            "|(OBJECT|OBSTACLE)\\s+(DETECTION|ALERTS?)\\s+ON)\\b"
    )

    /** Below this, a "destination" is almost certainly a recogniser fragment. */
    const val MIN_PLACE_QUERY_LENGTH = 3

    /** Trailing politeness dropped after the wake word ("...drishya please"). */
    private val WAKE_TRAILERS = setOf("PLEASE", "OK", "OKAY")

    /** Noises that must never be taken for a destination or a room name. */
    private val FILLER_WORDS = setOf(
        "UM", "UH", "UMM", "UHH", "ER", "ERM", "HMM", "HM", "AH", "OH",
        "OK", "OKAY", "YEAH", "YES", "NO", "WELL", "SO", "AND", "THE", "A"
    )

    // Whole-word mishears of "Drishya" the recogniser commonly returns. Deliberately
    // EXCLUDES common Indian names (DISHA, RICHA, TRISHA, DEESHA): hearing them in nearby
    // conversation false-woke the app.
    private val WAKE_VARIANTS = setOf(
        "JARVIS", "JARVES", "JERVIS", "JARWIS", "JAARVIS", "JARVISH", "JARVISS", "DJARVIS"
    )

    /**
     * Words within two edits of "Drishya" that are NOT it.
     *
     * Everyday names spoken nearby. Each false wake answers "Yes?" at the user out of
     * nowhere, and these three are common enough in this user's environment to be worth
     * naming — which is what buys the wider tolerance for everything else.
     */
    /** Openers that mean the next word is being addressed TO the phone. */
    private val WAKE_GREETINGS = setOf(
        "HEY", "HEYY", "HAY", "HI", "HII", "HELLO", "OK", "OKAY", "YO", "EY", "AY"
    )

    /** Words close to "Jarvis" that are NOT it — names and words spoken nearby. */
    private val NOT_THE_WAKE_WORD = setOf(
        "TRAVIS", "DAVIS", "HARVIS", "MARVIS", "HARVEY", "MARVIN", "JARRED", "CARVES", "SERVICE"
    )

    /**
     * Words that control the app and must never be re-read as somewhere to walk.
     *
     * "START" sits exactly 2 edits from "STAIRS", which was the fuzzy matcher's whole
     * tolerance — so "start recording" walked the user toward a staircase. A distance
     * threshold cannot fix that safely, because the problem is not that the words look alike;
     * it is that one of them already means something.
     */
    private val NEVER_A_DESTINATION = setOf(
        "START", "STARTS", "STARTING", "BEGIN", "RECORD", "RECORDING", "CREATE",
        "STOP", "STOPS", "CANCEL", "FINISH", "SAVE", "DISCARD", "DELETE", "ABORT",
        "FORGET", "UNDO", "RESTORE", "REPEAT", "AGAIN", "PARDON",
        "LISTEN", "LISTENING", "MUTE", "UNMUTE", "SLEEP", "WAKE",
        "ZOOM", "NEXT", "OPTION", "RESULT", "CHOICE", "NUMBER",
        "WHERE", "WHAT", "WHICH", "WHOSE", "READ", "TEXT", "MARK", "NAME",
        "PAUSE", "RESUME", "NAVIGATE", "NAVIGATION", "TAKE", "WALK", "HELP",
        "INSIDE", "OUTSIDE", "INDOOR", "OUTDOOR", "STATUS", "PLACE", "PLACES"
    )

    /**
     * Below this length a word only gets ONE edit of tolerance. Two edits on a five-letter
     * word rewrites nearly half of it, which is how ordinary speech kept turning into
     * destinations; six letters and up is where the recogniser's genuine near-misses sit
     * ("gordon" → GARDEN is 2 edits on a 6-letter word and must keep working).
     */
    private const val FUZZY_LOOSE_MIN_LENGTH = 6

    private val FUZZY_KEYWORDS = listOf(
        "WASHROOM" to "WASHROOM",
        "TOILET" to "WASHROOM",
        "BATHROOM" to "WASHROOM",
        "RESTROOM" to "WASHROOM",
        "STAIRS" to "STAIRS",
        "DRAWING" to "DRAWING_ROOM",
        "SLEEPING" to "SLEEPING_ROOM",
        "BEDROOM" to "SLEEPING_ROOM",
        "GARDEN" to "GARDEN"
    )
}
