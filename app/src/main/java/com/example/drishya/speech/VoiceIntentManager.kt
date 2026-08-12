package com.example.drishya.speech

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/**
 * Manages capturing user speech inputs and classifying them into navigation intents.
 *
 * Result tokens delivered to the callback:
 *  - destination/action tokens: STAIRS, WASHROOM, EXIT, READ_TEXT, WHAT_IS_IN_FRONT
 *  - NO_INPUT: nothing intelligible was heard (silence / no match)
 *  - SPEECH_ERROR: the recognition service itself failed (network, busy, etc.)
 *  - UNKNOWN: speech was recognized but didn't match any known command
 *  - NO_WAKE_WORD: (wake-word mode) speech was heard but did not address "Drishya" — ignore
 *  - WAKE_WORD_ONLY: (wake-word mode) "Hey Drishya" was heard with no / unclear command
 *    after it — the caller should acknowledge and capture the actual command next
 */
class VoiceIntentManager(private val context: Context) {

    /**
     * Set while a map recording is running. Two effects, both aimed at the same thing —
     * making "mark kitchen" land immediately: mapping commands skip the wake word (see
     * [resolveToken]), and endpointing is tightened because these commands are short and
     * spoken deliberately, so waiting 1.2 s for more words is dead time.
     */
    @Volatile
    var mappingMode: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var activeCallback: ((String) -> Unit)? = null
    private var isListening = false

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // The system recognizer plays tones when listening starts AND when it stops. For a
    // single tap that's fine, but the always-on loop re-arms every few seconds, turning
    // them into nonstop beeping. Android exposes no way to disable the tones, so while
    // passive (non user-triggered) sessions run we mute the streams they play on — and the
    // mute is HELD across sessions rather than restored per-session: un-muting at each
    // session end let the recognizer's *stop* tone escape right after, which the field
    // reported as "still beeping every few seconds". The mute is released the instant the
    // app itself needs to make sound (TTS guidance, hazard earcons — see the
    // DrishyaState.onAppAudioStarting handoff in NavigationForegroundService), when a
    // command session wants its audible confirmation beep, when listening pauses, or on
    // destroy.
    //
    // Verified on the field OnePlus (dumpsys audio): the recognizer tone plays on the
    // STREAM_MUSIC alias group, so that is what we mute; NOTIFICATION is included because
    // some builds route the tone there instead. NEVER mute STREAM_SYSTEM here — on
    // OnePlus/Oppo it is aliased to STREAM_RING, so the earlier attempt silently disabled
    // the user's incoming-call ringer.
    private var beepStreamsMuted = false
    private val beepStreams = intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION)

    /**
     * Mutes the tone streams, re-applying if the mute has drifted.
     *
     * The flag records INTENT, never truth. Anything else on the phone can unmute these
     * streams underneath us — most reliably the user's own volume-down press, which this
     * app forwards to STREAM_MUSIC as a normal volume change. The old version early-returned
     * whenever the flag said "already muted", so once the real mute was lost it was never
     * re-applied and every recogniser tone escaped from then on: a beep every few seconds,
     * for the rest of the session, which is exactly what was reported.
     *
     * Checking the actual stream state each time makes it self-healing — a lost mute comes
     * back on the next passive re-arm, a second or two later.
     */
    fun muteRecognizerBeep() {
        beepStreamsMuted = true
        for (stream in beepStreams) {
            try {
                if (!audioManager.isStreamMute(stream)) {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                }
            } catch (e: Exception) {
                Log.w("VoiceIntentManager", "Could not mute stream $stream: ${e.message}")
            }
        }
    }

    fun unmuteRecognizerBeep() {
        beepStreamsMuted = false
        for (stream in beepStreams) {
            try {
                if (audioManager.isStreamMute(stream)) {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
                }
            } catch (e: Exception) {
                Log.w("VoiceIntentManager", "Could not unmute stream $stream: ${e.message}")
            }
        }
    }

    /**
     * Resolves spoken text against the ACTIVE indoor map's room names and aliases,
     * returning the node id — so destinations from AI-ingested maps ("kitchen",
     * "seminar hall") are reachable by voice without being in the fixed vocabulary.
     * Consulted after fixed-intent matching, before fuzzy matching.
     */
    @Volatile
    var destinationResolver: ((String) -> String?)? = null

    /**
     * Fired the instant a listening session actually starts/stops capturing audio —
     * true right before the recognizer opens the mic, false the moment a result/error
     * lands. The continuous hands-free loop and the TTS mic-gate both key off this
     * instead of callers juggling the shared state themselves, which used to leave a
     * window where a session was genuinely listening but the gate still read "closed".
     */
    @Volatile
    var onListeningStateChanged: ((Boolean) -> Unit)? = null

    // ── Partial-result fast path (see onPartialResults) ──
    private var lastPartialText: String = ""
    private var partialRequireWakeWord = false

    /**
     * Fires once a partial transcription has stopped changing. If it already resolves to a
     * real command, the session is ended early and the result delivered — skipping the
     * recogniser's own silence timeout.
     */
    private val partialSettleRunnable = Runnable {
        val text = lastPartialText
        if (text.isBlank() || activeCallback == null) return@Runnable
        val token = resolveToken(text, partialRequireWakeWord)
        if (token in UNRESOLVED_TOKENS || token == "WAKE_WORD_ONLY") return@Runnable

        Log.d("VoiceIntentManager", "Acting on settled partial \"$text\" -> $token")
        // Cancel rather than stop: cancelling is silent, and the result is already known.
        speechRecognizer?.cancel()
        isListening = false
        deliverResult(token)
    }

    // Watchdog: if the recognizer never delivers a result or error (a known Android
    // failure mode), force-recover so the app doesn't stay deaf until restart.
    private val watchdogRunnable = Runnable {
        Log.e("VoiceIntentManager", "Recognition watchdog fired — recognizer appears stuck, recovering")
        speechRecognizer?.cancel()
        recreateRecognizer()
        isListening = false
        deliverResult("NO_INPUT")
    }

    init {
        // SpeechRecognizer must be created and destroyed on the main thread of the application
        runOnMainThread { createRecognizer() }
    }

    private fun createRecognizer() {
        if (SpeechRecognizer.isRecognitionAvailable(context)) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context)
        } else {
            Log.e("VoiceIntentManager", "Speech recognition is not available on this device")
        }
    }

    /**
     * The system SpeechRecognizer can get permanently stuck reporting ERROR_RECOGNIZER_BUSY
     * or ERROR_CLIENT after a failed session; destroying and recreating it is the only
     * reliable recovery, otherwise every later tap silently does nothing.
     */
    private fun recreateRecognizer() {
        speechRecognizer?.destroy()
        speechRecognizer = null
        createRecognizer()
    }

    /** Delivers a result exactly once per listening session. */
    private fun deliverResult(token: String) {
        val callback = activeCallback ?: return
        activeCallback = null
        isListening = false
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.removeCallbacks(partialSettleRunnable)
        // NOTE: deliberately NOT un-muting here — the recognizer's STOP tone plays right
        // after this, and restoring the stream first let it beep at every passive session
        // end. The service releases the mute at the real boundaries (command session,
        // pause, destroy).
        // The mic is now closed — release the gate BEFORE running the callback, so any
        // spoken response the callback triggers isn't muted by a stale "still listening".
        onListeningStateChanged?.invoke(false)
        callback(token)
    }

    /**
     * Helper function to guarantee code execution on the main UI thread.
     */
    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    /**
     * Starts listening for voice input. Classifies the input and sends the token back via
     * the callback. [suppressBeep] mutes the system recognizer's start tone for this
     * session — used by the always-on loop's passive re-arms so it doesn't beep endlessly;
     * left false for explicit user triggers, where a beep is the wanted confirmation.
     * [requireWakeWord] gates the result on hearing "Drishya" (see [resolveToken]): the
     * passive always-on sessions set it; command captures (post-wake / manual) do not.
     */
    fun startListening(
        suppressBeep: Boolean = false,
        requireWakeWord: Boolean = false,
        callback: (String) -> Unit
    ) {
        runOnMainThread {
            if (isListening) {
                // A re-tap means "I spoke too early / it didn't hear me — try again NOW".
                // The old session's callback used to be dropped silently — harmless for a
                // single tap, but the continuous hands-free loop awaits its result via a
                // suspended coroutine, and a callback that never fires leaves it hung
                // forever. Deliver SUPERSEDED so every caller always gets an answer.
                Log.w("VoiceIntentManager", "Restarting active listening session on user request")
                mainHandler.removeCallbacks(watchdogRunnable)
                speechRecognizer?.cancel()
                isListening = false
                val staleCallback = activeCallback
                activeCallback = null
                staleCallback?.invoke("SUPERSEDED")
            }

            activeCallback = callback
            lastPartialText = ""
            partialRequireWakeWord = requireWakeWord
            mainHandler.removeCallbacks(partialSettleRunnable)
            val recognizer = speechRecognizer
            if (recognizer == null) {
                Log.e("VoiceIntentManager", "SpeechRecognizer not initialized or unavailable")
                deliverResult("SPEECH_ERROR")
                return@runOnMainThread
            }

            val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                // en-IN, not en-US: Google ships a dedicated Indian-English acoustic model,
                // and against the US one this user's speech was coming back transcribed as
                // Hindi ("baat hai bhai"), so commands never matched anything.
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, RECOGNIZER_LOCALE)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, RECOGNIZER_LOCALE)
                // Deliberately NOT setting EXTRA_PREFER_OFFLINE. Forcing online recognition
                // put a network round trip inside a loop that re-arms every few seconds, in
                // an app whose whole point is working in corridors and stairwells. Letting
                // the system choose keeps the on-device model available when there's no
                // signal, which is when navigation matters most.
                // Several hypotheses, not one. The top result is often a near-miss of a
                // command ("start napping") while the right words sit second — matching
                // across all of them is the cheapest accuracy win available here.
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_ALTERNATIVES)
                // Streamed transcriptions are what the fast path above acts on.
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                // Shorter end-of-speech silence so short commands ("washroom") come back
                // quickly instead of waiting through the recognizer's default long timeout.
                val silenceMs = if (mappingMode) MAPPING_SILENCE_MS else DEFAULT_SILENCE_MS
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.d("VoiceIntentManager", "User can start speaking now")
                }

                override fun onBeginningOfSpeech() {
                    Log.d("VoiceIntentManager", "Speech input started")
                }

                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    Log.d("VoiceIntentManager", "Speech input ended")
                }

                override fun onError(error: Int) {
                    isListening = false
                    val errorStr = getErrorMessage(error)
                    Log.e("VoiceIntentManager", "RecognitionListener error: $errorStr")

                    // A busy/client-errored recognizer stays broken until recreated.
                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT
                    ) {
                        recreateRecognizer()
                    }

                    val token = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "NO_INPUT"
                        else -> "SPEECH_ERROR"
                    }
                    deliverResult(token)
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?: arrayListOf()
                    val rawText = matches.firstOrNull() ?: ""
                    Log.d(
                        "VoiceIntentManager",
                        "Recognized (wakeWord=$requireWakeWord): ${matches.joinToString(" | ")}"
                    )

                    // Take the first alternative that resolves to something real. A phrase
                    // the top hypothesis garbled is frequently intact in the second.
                    var token = resolveToken(rawText, requireWakeWord)
                    if (token in UNRESOLVED_TOKENS) {
                        for (alternative in matches.drop(1)) {
                            val alt = resolveToken(alternative, requireWakeWord)
                            if (alt !in UNRESOLVED_TOKENS) {
                                Log.d("VoiceIntentManager", "Matched alternative \"$alternative\" -> $alt")
                                token = alt
                                break
                            }
                        }
                    }
                    Log.d("VoiceIntentManager", "Resolved token: $token")

                    deliverResult(token)
                }

                /**
                 * ── The fast path ──
                 *
                 * The recogniser streams partial transcriptions while the user is still
                 * talking, then waits out a silence timeout before declaring the utterance
                 * finished. That timeout is dead air: for "washroom" — three quarters of a
                 * second of speech — the app used to sit silent for another 1.2 s before
                 * reacting, which is most of what "it feels slow" actually was.
                 *
                 * So a partial that already resolves to a real command is acted on without
                 * waiting. The guard against acting too early is that the text must have
                 * STOPPED CHANGING for [PARTIAL_SETTLE_MS]: "stop" is still changing while
                 * someone is part-way through "stop mapping", so the prefix cannot fire the
                 * wrong command. It is custom endpointing, roughly a second faster than the
                 * recogniser's own.
                 */
                override fun onPartialResults(partialResults: Bundle?) {
                    if (activeCallback == null) return
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isEmpty()) return

                    if (text != lastPartialText) {
                        lastPartialText = text
                        mainHandler.removeCallbacks(partialSettleRunnable)
                        mainHandler.postDelayed(partialSettleRunnable, PARTIAL_SETTLE_MS)
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            isListening = true
            // Passive sessions acquire (or keep holding) the mute BEFORE the mic opens so
            // the start tone is swallowed; a command session explicitly releases it so its
            // start tone is audible as the "speak now" confirmation.
            if (suppressBeep) muteRecognizerBeep() else unmuteRecognizerBeep()
            onListeningStateChanged?.invoke(true)
            recognizer.startListening(recognizerIntent)
            mainHandler.postDelayed(watchdogRunnable, WATCHDOG_TIMEOUT_MS)
        }
    }

    /**
     * Cancels active recognition.
     */
    fun stopListening() {
        runOnMainThread {
            mainHandler.removeCallbacks(watchdogRunnable)
            if (isListening) {
                speechRecognizer?.cancel()
            }
            // If a caller (the continuous loop) is suspended awaiting this session's
            // result, it MUST still get one or it hangs forever — hand it CANCELLED.
            // deliverResult also flips isListening off and releases the mic gate.
            if (activeCallback != null) {
                deliverResult("CANCELLED")
            } else {
                isListening = false
            }
            Log.d("VoiceIntentManager", "Cancelled speech listening")
        }
    }

    /**
     * Cleans up SpeechRecognizer resources. Must be called in onDestroy of context lifecycle.
     */
    fun destroy() {
        runOnMainThread {
            Log.d("VoiceIntentManager", "Destroying SpeechRecognizer resources")
            mainHandler.removeCallbacks(watchdogRunnable)
            // Never leave a stream muted behind us.
            unmuteRecognizerBeep()
            speechRecognizer?.destroy()
            speechRecognizer = null
            activeCallback = null
            isListening = false
        }
    }

    /**
     * Turns raw recognized text into a delivery token, honoring wake-word mode.
     *
     * In wake-word mode nothing is acted on unless the user addressed "Drishya":
     *  - no wake word            → NO_WAKE_WORD  (caller ignores it silently)
     *  - "Hey Drishya" + command → the command's token ("take me to the washroom" → WASHROOM)
     *  - "Hey Drishya" alone / unclear command → WAKE_WORD_ONLY (caller says "Yes?" and listens)
     * Outside wake-word mode (an explicit tap/headset trigger, or the follow-up command
     * capture) every phrase is classified directly — the trigger itself was the wake signal.
     */
    private fun resolveToken(rawText: String, requireWakeWord: Boolean): String {
        if (!requireWakeWord) return classify(rawText)
        if (!containsWakeWord(rawText)) {
            // While recording a map, MAPPING commands are accepted without the wake word.
            //
            // Marking normally costs two recognizer sessions — "Hey Drishya" (~2-3 s), a
            // beep, then "mark kitchen" (~2-3 s) — so a place took 5-8 seconds to land and
            // the user had to speak twice at every doorway. During a recording they are
            // doing nothing else, so one session is enough. Everything that is NOT a
            // mapping command still requires the wake word, so ambient conversation can't
            // start a route or cancel anything.
            if (mappingMode) {
                val token = classify(rawText)
                if (token.startsWith(MARK_PLACE_PREFIX) || token in MAPPING_TOKENS) return token
            }
            return "NO_WAKE_WORD"
        }
        val remainder = stripWakeWord(rawText)
        if (remainder.isBlank()) return "WAKE_WORD_ONLY"
        val classified = classify(remainder)
        // Addressed us but the command was unintelligible — prompt rather than ignore.
        return if (classified == "UNKNOWN") "WAKE_WORD_ONLY" else classified
    }

    /**
     * True if the text plausibly contains the wake word "Drishya". The English recognizer
     * mangles the name badly, so we accept a substring hit on its stable middle ("DRISH"/
     * "RISHYA") plus a fuzzy (edit-distance) match against the whole word and known mishears.
     */
    fun containsWakeWord(text: String): Boolean {
        val up = text.uppercase(Locale.US)
        if (up.contains("DRISH") || up.contains("RISHYA")) return true
        val words = up.split(Regex("[^A-Z]+")).filter { it.length >= 4 }
        for (w in words) {
            if (w in WAKE_VARIANTS) return true
            // Edit distance kept at 1 (not 2): at 2 the net catches everyday names spoken
            // nearby — KRISHNA, TRISHNA — and every false wake beeps/answers "Yes?" at the
            // user out of nowhere (field-reported). Genuine recognizer mishears that far
            // off belong in WAKE_VARIANTS explicitly instead.
            if (editDistance(w, "DRISHYA") <= 1) return true
        }
        return false
    }

    /** Returns the phrase after the wake word (the actual command), or "" if none follows. */
    fun stripWakeWord(text: String): String {
        val words = text.uppercase(Locale.US).split(Regex("\\s+")).filter { it.isNotBlank() }
        val idx = words.indexOfFirst { isWakeToken(it) }
        // Wake word matched only as a glued substring (e.g. "HEYDRISHYA") — nothing to keep.
        if (idx < 0) return ""
        // Also drop a trailing polite filler if that's all that's left ("...drishya please").
        return words.drop(idx + 1)
            .filter { it != "PLEASE" }
            .joinToString(" ")
            .trim()
    }

    private fun isWakeToken(w: String): Boolean =
        w.contains("DRISH") || w.contains("RISHYA") || w in WAKE_VARIANTS ||
                editDistance(w, "DRISHYA") <= 1

    /**
     * Heuristically classifies the recognized text to map into project targets.
     * Specific destinations (stairs, washroom) are checked before the broad EXIT
     * keywords, and EXIT words must match as whole words — previously "route to
     * washroom" matched EXIT because "route" contains "out".
     *
     * Control intents (STOP / WHERE_AM_I / REPEAT) come before destinations so
     * "stop going to the washroom" cancels rather than re-navigating. When nothing
     * matches exactly, a fuzzy pass (edit distance ≤ 2 per word) absorbs the speech
     * recognizer's near-misses — "gordon" → GARDEN, "bassroom" → BATHROOM.
     */
    fun classify(text: String): String {
        val uppercaseText = text.uppercase(Locale.US).trim()

        // ── Map recording ──
        // Checked FIRST: while recording, "mark kitchen" must record a place, not be
        // mistaken for a request to navigate to one. These also carry a payload (the
        // place name), so they can't live in the fixed-token table below.
        // "am I recording", "mapping status", "what have I marked" — asked mid-walk when the
        // user isn't sure a command landed. Checked before START so "am I mapping" doesn't
        // start a recording it was only asking about.
        if (MAPPING_STATUS_PATTERN.containsMatchIn(uppercaseText)) return "MAPPING_STATUS"
        if (START_MAPPING_PATTERN.containsMatchIn(uppercaseText)) return "START_MAPPING"
        if (FINISH_MAPPING_PATTERN.containsMatchIn(uppercaseText)) return "FINISH_MAPPING"
        if (CANCEL_MAPPING_PATTERN.containsMatchIn(uppercaseText)) return "CANCEL_MAPPING"
        if (UNDO_CANCEL_PATTERN.containsMatchIn(uppercaseText)) return "UNDO_CANCEL_MAPPING"
        extractMarkName(uppercaseText, text)?.let { return "$MARK_PLACE_PREFIX$it" }

        // Picking from a spoken result list ("the second one"). Checked before everything
        // else because "number two" is meaningless as a destination and would otherwise
        // fall through to a place lookup for a place called "two".
        extractResultChoice(uppercaseText)?.let { return "$PICK_RESULT_PREFIX$it" }

        val exact = when {
            // ── Map and route questions, all answerable without looking at the screen ──
            // Checked before the generic WHERE/FRONT keywords below, which are broad enough
            // to swallow several of them.
            // Before NEXT_TURN: "next option" is about the destination, not the route.
            NEXT_OPTION_PATTERN.containsMatchIn(uppercaseText) -> "NEXT_OPTION"
            NEXT_TURN_PATTERN.containsMatchIn(uppercaseText) -> "NEXT_TURN"
            FACING_PATTERN.containsMatchIn(uppercaseText) -> "FACING"
            NEARBY_PATTERN.containsMatchIn(uppercaseText) -> "NEARBY"
            MAP_RECENTER_PATTERN.containsMatchIn(uppercaseText) -> "MAP_RECENTER"
            MAP_ZOOM_IN_PATTERN.containsMatchIn(uppercaseText) -> "MAP_ZOOM_IN"
            MAP_ZOOM_OUT_PATTERN.containsMatchIn(uppercaseText) -> "MAP_ZOOM_OUT"
            // Environment override. Checked early: "I'm outside" must pin the mode, not be
            // mistaken for a destination named "outside".
            AUTO_MODE_PATTERN.containsMatchIn(uppercaseText) -> "MODE_AUTO"
            OUTDOOR_MODE_PATTERN.containsMatchIn(uppercaseText) -> "MODE_OUTDOOR"
            INDOOR_MODE_PATTERN.containsMatchIn(uppercaseText) -> "MODE_INDOOR"
            // Object-alert mute. Checked before PAUSE_LISTENING and STOP: "stop object
            // detection" must silence the object lane, not the microphone or the route.
            UNMUTE_OBJECTS_PATTERN.containsMatchIn(uppercaseText) -> "UNMUTE_OBJECTS"
            MUTE_OBJECTS_PATTERN.containsMatchIn(uppercaseText) -> "MUTE_OBJECTS"
            // Pause/resume of the always-on mic itself. Checked before STOP so
            // "stop listening" silences the mic instead of cancelling navigation.
            PAUSE_LISTEN_PATTERN.containsMatchIn(uppercaseText) -> "PAUSE_LISTENING"
            RESUME_LISTEN_PATTERN.containsMatchIn(uppercaseText) -> "RESUME_LISTENING"
            STOP_PATTERN.containsMatchIn(uppercaseText) -> "STOP"
            // Before WHERE and FRONT checks: "who is in front" is a face question,
            // not a location or obstacle one.
            WHO_PATTERN.containsMatchIn(uppercaseText) -> "WHO_IS_THERE"
            uppercaseText.contains("WHERE") || uppercaseText.contains("HOW FAR") ||
                    uppercaseText.contains("REMAINING") -> "WHERE_AM_I"
            uppercaseText.contains("REPEAT") || uppercaseText.contains("AGAIN") -> "REPEAT"
            uppercaseText.contains("STAIR") -> "STAIRS"
            uppercaseText.contains("WASHROOM") || uppercaseText.contains("TOILET") ||
                    uppercaseText.contains("BATHROOM") || uppercaseText.contains("RESTROOM") -> "WASHROOM"
            uppercaseText.contains("DRAWING") -> "DRAWING_ROOM"
            uppercaseText.contains("SLEEP") || uppercaseText.contains("BEDROOM") ||
                    uppercaseText.contains("BED ROOM") -> "SLEEPING_ROOM"
            uppercaseText.contains("GARDEN") -> "GARDEN"
            EXIT_PATTERN.containsMatchIn(uppercaseText) -> "EXIT"
            uppercaseText.contains("READ") || uppercaseText.contains("TEXT") ||
                    uppercaseText.contains("OCR") || uppercaseText.contains("SIGN") -> "READ_TEXT"
            uppercaseText.contains("FRONT") || uppercaseText.contains("AHEAD") ||
                    uppercaseText.contains("DESCRIBE") || uppercaseText.contains("OBSTACLE") ||
                    uppercaseText.contains("OBJECT") || uppercaseText.contains("DETECT") -> "WHAT_IS_IN_FRONT"
            else -> null
        }
        if (exact != null) return exact
        destinationResolver?.invoke(uppercaseText)?.let { return it }
        fuzzyDestination(uppercaseText)?.let { return it }
        // Nothing on the indoor map matched, but the phrasing is clearly a request to go
        // somewhere ("take me to the pharmacy") — hand the place name to the caller so it
        // can be looked up as a real-world destination. Everything else is UNKNOWN.
        extractPlaceQuery(uppercaseText, text)?.let { return "$PLACE_QUERY_PREFIX$it" }
        return "UNKNOWN"
    }

    /**
     * Reads "the second one" / "number 2" / "take me to the third" as a list position.
     *
     * Deliberately narrow. A bare "two" is far more likely to be a mis-hear or part of a
     * place name than a selection, so a positional word ("number", "option", "the … one")
     * has to be present — picking the wrong destination silently is worse than asking again.
     */
    private fun extractResultChoice(upper: String): Int? {
        val match = Regex(
            "\\b(?:NUMBER|OPTION|RESULT|CHOICE)\\s+(\\d+|${ORDINALS.keys.joinToString("|")})\\b" +
                "|\\bTHE\\s+(${ORDINALS.keys.joinToString("|")})\\s+ONE\\b"
        ).find(upper) ?: return null
        val token = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
        return token.toIntOrNull() ?: ORDINALS[token]
    }

    /**
     * Pulls the place name out of a "mark this as the kitchen" style phrase. Original
     * casing is preserved because the name is spoken back and shown in the map library.
     */
    private fun extractMarkName(upper: String, original: String): String? {
        val match = MARK_PLACE_PATTERN.find(upper) ?: return null
        val start = match.range.last + 1
        if (start >= original.length) return null
        var target = original.substring(start).trim().trim('.', ',', '?', '!')
        // "mark this as the kitchen" / "save this place as kitchen" → "kitchen"
        for (filler in MARK_FILLERS) {
            if (target.uppercase(Locale.US).startsWith(filler)) {
                target = target.substring(filler.length).trim()
            }
        }
        return target.takeIf { it.length >= MIN_PLACE_QUERY_LENGTH }
    }

    /**
     * Pulls the destination out of a navigation phrase, preserving the ORIGINAL casing
     * (place search works far better on "Connaught Place" than on "CONNAUGHT PLACE").
     * Returns null when the phrase isn't a navigation request at all, so ordinary
     * unintelligible speech still classifies as UNKNOWN.
     */
    private fun extractPlaceQuery(upper: String, original: String): String? {
        val match = NAVIGATE_TO_PATTERN.find(upper) ?: return null
        // Slice the same span out of the original text to keep its capitalization.
        val start = match.range.last + 1
        if (start >= original.length) return null
        val target = original.substring(start).trim().trim('.', ',', '?', '!')
        // Strip a leading article the recognizer commonly includes.
        val cleaned = target.removePrefix("the ").removePrefix("The ").trim()
        return cleaned.takeIf { it.length >= MIN_PLACE_QUERY_LENGTH }
    }

    /**
     * Word-by-word fuzzy match against destination keywords, tolerating up to 2 character
     * edits — the on-device recognizer regularly mangles short command words. Words under
     * 4 characters are skipped: at that length 2 edits matches almost anything.
     */
    private fun fuzzyDestination(uppercaseText: String): String? {
        val words = uppercaseText.split(Regex("[^A-Z]+")).filter { it.length >= 4 }
        for (word in words) {
            for ((keyword, token) in FUZZY_KEYWORDS) {
                if (editDistance(word, keyword) <= 2) return token
            }
        }
        return null
    }

    private fun editDistance(a: String, b: String): Int {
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

    private fun getErrorMessage(errorCode: Int): String {
        return when (errorCode) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
            SpeechRecognizer.ERROR_CLIENT -> "Client side error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Insufficient permissions"
            SpeechRecognizer.ERROR_NETWORK -> "Network error"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
            SpeechRecognizer.ERROR_NO_MATCH -> "No match"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RecognitionService busy"
            SpeechRecognizer.ERROR_SERVER -> "Server error"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech input"
            else -> "Unknown error ($errorCode)"
        }
    }

    companion object {
        /**
         * Marks a token carrying a free-form real-world destination the indoor map didn't
         * recognize. The service strips the prefix and resolves it via place search.
         */
        const val PLACE_QUERY_PREFIX = "PLACE_QUERY:"

        /** "take me to …", "navigate to …", "go to …", "directions to …". */
        private val NAVIGATE_TO_PATTERN =
            Regex("\\b(TAKE ME TO|NAVIGATE TO|GO TO|DIRECTIONS TO|WALK TO|HEAD TO|BRING ME TO)\\b")

        // ── Map recording by walking ──

        /** Carries the place name the user just marked, e.g. "MARK_PLACE:Kitchen". */
        const val MARK_PLACE_PREFIX = "MARK_PLACE:"

        /** Carries a 1-based position into a previously spoken list of search results. */
        const val PICK_RESULT_PREFIX = "PICK_RESULT:"

        private val START_MAPPING_PATTERN =
            Regex("\\b((START|BEGIN|RECORD) (MAPPING|A MAP|THE MAP|MAP)|MAP THIS (PLACE|HOUSE|FLOOR|BUILDING))\\b")

        /** "am I recording", "mapping status", "how many places", "what have I marked". */
        private val MAPPING_STATUS_PATTERN = Regex(
            "\\b(AM I (RECORDING|MAPPING)|(MAPPING|RECORDING) STATUS" +
                "|ARE YOU (RECORDING|MAPPING)|IS (MAPPING|RECORDING) (ON|RUNNING)" +
                "|HOW MANY (PLACES|ROOMS|MARKS)|WHAT HAVE I (MARKED|RECORDED))\\b"
        )

        // Anything that means "I'm done" SAVES, including "stop" — the word people reach
        // for most often. Throwing work away is reserved for words that say so explicitly,
        // so the common phrasing can never cost someone their walk.
        private val FINISH_MAPPING_PATTERN =
            Regex("\\b((FINISH|STOP|END|SAVE|COMPLETE|DONE( WITH)?) (THE )?(MAPPING|MAP|RECORDING))\\b")

        private val CANCEL_MAPPING_PATTERN =
            Regex("\\b((DISCARD|CANCEL|ABORT|DELETE|FORGET) (THE )?(MAPPING|MAP|RECORDING))\\b")

        // ── Voice access to everything the map shows ──
        // The map exists for a sighted helper; the person the app is for gets the same
        // facts through these. Anything the screen can answer, a question can.

        /** "what's next", "next turn", "what do I do now". */
        private val NEXT_TURN_PATTERN = Regex(
            "\\b(NEXT (TURN|DIRECTION|STEP|INSTRUCTION)|WHAT'?S NEXT" +
                "|WHAT DO I DO( NOW)?|WHICH WAY (DO I GO|NOW))\\b"
        )

        /** "which way am I facing", "what direction am I facing". */
        private val FACING_PATTERN = Regex(
            "\\b((WHICH|WHAT) (WAY|DIRECTION) (AM I|IM) FACING|WHICH WAY AM I POINTING" +
                "|WHAT'?S MY (HEADING|DIRECTION)|AM I FACING)\\b"
        )

        /** "what's nearby", "what's around here". */
        private val NEARBY_PATTERN = Regex(
            "\\b(WHAT'?S (NEARBY|AROUND|CLOSE BY)|WHAT IS (NEARBY|AROUND)" +
                "|(ANYTHING|PLACES) (NEARBY|AROUND))\\b"
        )

        private val MAP_RECENTER_PATTERN =
            Regex("\\b((RE)?C[EN]NT(ER|RE) (THE )?MAP|CENTRE ON ME|CENTER ON ME|FOLLOW ME)\\b")
        private val MAP_ZOOM_IN_PATTERN = Regex("\\bZOOM IN\\b")
        private val MAP_ZOOM_OUT_PATTERN = Regex("\\bZOOM OUT\\b")

        /** "next option" — the nearest match was the wrong one, try the one after it. */
        private val NEXT_OPTION_PATTERN = Regex(
            "\b(NEXT (OPTION|ONE|PLACE|RESULT)|ANOTHER (ONE|PLACE)" +
                "|NOT (THAT|THIS) ONE|DIFFERENT (ONE|PLACE)|SOMEWHERE ELSE)\b"
        )

        /** Words for choosing from a spoken list of search results. */
        private val ORDINALS = mapOf(
            "FIRST" to 1, "SECOND" to 2, "THIRD" to 3, "FOURTH" to 4, "FIFTH" to 5,
            "ONE" to 1, "TWO" to 2, "THREE" to 3, "FOUR" to 4, "FIVE" to 5
        )

        /** Pins indoor/outdoor mode when automatic detection reads the situation wrong. */
        private val OUTDOOR_MODE_PATTERN =
            Regex("\b((I'?M |I AM )?(OUTSIDE|OUTDOORS)|OUTDOOR MODE|GO OUTDOOR)\b")
        private val INDOOR_MODE_PATTERN =
            Regex("\b((I'?M |I AM )?(INSIDE|INDOORS)|INDOOR MODE|GO INDOOR)\b")
        private val AUTO_MODE_PATTERN =
            Regex("\b(AUTO(MATIC)? MODE|DETECT (MODE|AUTOMATICALLY))\b")

        /** "undo" — puts back a recording cancelled by mistake (see MapRecorder.undoCancel). */
        private val UNDO_CANCEL_PATTERN =
            Regex("\\b(UNDO|RESTORE (THE )?(RECORDING|MAP)|BRING (IT|THAT) BACK)\\b")

        /** "mark kitchen", "this is the kitchen", "save this as kitchen". */
        private val MARK_PLACE_PATTERN =
            Regex("\\b(MARK|THIS IS|SAVE THIS AS|CALL THIS|NAME THIS|ADD PLACE)\\b")

        /** Filler words between the verb and the actual name, stripped before use. */
        private val MARK_FILLERS = listOf("THIS AS THE ", "THIS AS ", "AS THE ", "AS ", "THE ", "A ")

        /** Below this, a "destination" is almost certainly a recognizer fragment. */
        private const val MIN_PLACE_QUERY_LENGTH = 3

        private val EXIT_PATTERN = Regex("\\b(EXIT|OUT|LEAVE)\\b")
        private val STOP_PATTERN = Regex("\\b(STOP|CANCEL|HALT)\\b")
        private val WHO_PATTERN = Regex("\\bWHO('?S)?\\b")
        // "stop/pause listening", "go to sleep", "mute" → stand the always-on mic down.
        private val PAUSE_LISTEN_PATTERN =
            Regex("\\b((STOP|PAUSE|QUIT) LISTENING|GO TO SLEEP|SLEEP MODE|STOP HEARING|MUTE)\\b")
        // "start/resume listening", "wake up", "listen to me" → bring the mic back.
        private val RESUME_LISTEN_PATTERN =
            Regex("\\b((START|RESUME|KEEP) LISTENING|WAKE UP|LISTEN TO ME|UNMUTE)\\b")

        // Silence the OBJECT lane only — the mic, route guidance and face announcements
        // keep working. Phrased broadly because this is what a user says when the app is
        // annoying them, and it has to work the first time they ask.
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
        private const val WATCHDOG_TIMEOUT_MS = 12000L

        /** Tokens accepted without the wake word while recording a map. */
        private val MAPPING_TOKENS = setOf(
            "FINISH_MAPPING", "CANCEL_MAPPING", "MAPPING_STATUS", "UNDO_CANCEL_MAPPING"
        )

        /** Indian English: the model that actually matches this user's speech. */
        private const val RECOGNIZER_LOCALE = "en-IN"

        /** Hypotheses requested per session (see onResults). */
        private const val MAX_ALTERNATIVES = 5

        /** Tokens meaning "nothing usable" — worth retrying against other hypotheses. */
        private val UNRESOLVED_TOKENS = setOf("UNKNOWN", "NO_WAKE_WORD", "NO_INPUT")

        /** How long the recognizer waits for more speech before returning a result. */
        private const val DEFAULT_SILENCE_MS = 900L

        /**
         * How long a partial transcription must stay unchanged before it is acted on.
         * Short enough to beat the recogniser's own endpointing by a clear margin, long
         * enough that a prefix ("stop") cannot fire while a longer command ("stop mapping")
         * is still being spoken.
         */
        private const val PARTIAL_SETTLE_MS = 400L

        /** Mapping commands are short and deliberate; the extra wait is pure latency. */
        private const val MAPPING_SILENCE_MS = 700L

        // Whole-word mishears of "Drishya" the Google recognizer commonly returns, used
        // alongside substring + fuzzy matching so the wake word is caught despite garbling.
        // Deliberately EXCLUDES common Indian names/words (DISHA, RICHA, TRISHA, DEESHA):
        // hearing them in nearby conversation false-woke the app. If the user's own
        // pronunciation transcribes as one of those, re-add that exact word only.
        private val WAKE_VARIANTS = setOf(
            "DRISHYA", "DRISHA", "DRISHI", "DRISHYAA", "DRISHYAH", "DRISYA", "DRISHIYA",
            "TRISHYA", "DISHYA", "DREESHA", "DRESHA", "RISHYA", "DRICHA", "DRISHYAJI"
        )

        // keyword → classified token, used by the fuzzy pass only after exact matching fails.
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
}
