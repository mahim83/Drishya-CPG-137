package com.example.drishya.voice

/**
 * Where the conversation currently stands.
 *
 * The old pipeline had exactly one bit of conversational memory — a boolean saying whether
 * the next microphone session should skip the wake word — and classified every utterance
 * against the same flat keyword table regardless of what had just been said. That is why
 * "navigate" answered "I did not understand" instead of asking where to, and why a bare
 * place name spoken straight after a question went nowhere: there was no state in which a
 * bare place name MEANT anything.
 *
 * These states exist so a phrase can be read in context. "Apollo Pharmacy" is an answer in
 * [WAITING_FOR_DESTINATION] and a wake-word-less noise in [IDLE], and the difference is not
 * something keyword matching can recover.
 */
enum class ConversationState {
    /** Nothing in progress. The wake word is required to say anything to Drishya. */
    IDLE,

    /** "Hey Drishya" was heard; the acknowledgement is being spoken. */
    WAKE_WORD_DETECTED,

    /** The microphone is open for a command, no wake word needed. */
    LISTENING,

    /** A command was understood and is being executed. */
    PROCESSING_COMMAND,

    /** "Where would you like to go?" is being spoken. */
    ASKING_DESTINATION,

    /** The question has been asked; the next thing heard is treated as a place name. */
    WAITING_FOR_DESTINATION,

    /** A place lookup is in flight. */
    SEARCHING_DESTINATION,

    /** Several candidates were offered; the next thing heard may be a choice. */
    DESTINATION_SELECTION,

    /** A route is running. */
    NAVIGATING,

    /** An OCR read is in flight. */
    READING_TEXT,

    /** A map recording is running; marking commands skip the wake word. */
    MAPPING,

    /** Recognition or an API failed and the user is being helped back on track. */
    ERROR_RECOVERY,

    /** "Stop listening" — the microphone is stood down until explicitly resumed. */
    SLEEPING;

    /**
     * True when speech should be accepted WITHOUT the wake word.
     *
     * This is the whole of requirement "do not overuse the wake word": having just been
     * asked a question, a person answers it — they do not re-address the assistant by name,
     * and an app that demands they do is one they will describe as broken.
     *
     * Deliberately excludes [NAVIGATING]: a route is long, the user is out in the world with
     * other people talking, and an open ear during all of it would let overheard speech
     * cancel their journey.
     */
    val acceptsFollowUp: Boolean
        get() = this == LISTENING ||
            this == WAITING_FOR_DESTINATION ||
            this == DESTINATION_SELECTION ||
            this == MAPPING
}

/**
 * The conversation's memory: what we are doing, what we last said, and what we are waiting
 * to hear. Pure Kotlin and clock-injectable so the timing rules are testable without a phone.
 *
 * Two responsibilities that used to be scattered across the service and lost on every
 * restart of the listening loop:
 *
 *  1. FOLLOW-UP CONTEXT — the destination under discussion, so "how far?" and "what's next?"
 *     have a subject without the user restating it.
 *  2. THE UNANSWERED-QUESTION LADDER — asked once, reprompt once, then hand back to the wake
 *     word. Without a bound, an unanswered question left the microphone open indefinitely;
 *     with too tight a bound the user is cut off while still thinking.
 */
class ConversationContext(private val clock: () -> Long = { System.currentTimeMillis() }) {

    @Volatile
    var state: ConversationState = ConversationState.IDLE
        private set

    /** When [state] was entered — drives every timeout below. */
    @Volatile
    var stateSinceMs: Long = clock()
        private set

    /** The place the conversation is about, so follow-ups need no subject. */
    @Volatile
    var activeDestination: String? = null
        private set

    /**
     * The last thing Drishya said that carried information, verbatim.
     *
     * "Repeat" used to re-read the current navigation instruction, which is a DIFFERENT
     * sentence from whatever was last spoken — ask "how far?", then "repeat", and the answer
     * changed. A person asking for a repeat is telling you they did not catch it; giving
     * them something else is the one response guaranteed to be wrong.
     */
    @Volatile
    var lastSpoken: String? = null
        private set

    /** Consecutive questions that went unanswered, for the reprompt ladder. */
    @Volatile
    var unansweredPrompts: Int = 0
        private set

    fun transition(to: ConversationState) {
        if (to == state) return
        state = to
        stateSinceMs = clock()
        if (to != ConversationState.WAITING_FOR_DESTINATION &&
            to != ConversationState.DESTINATION_SELECTION
        ) {
            unansweredPrompts = 0
        }
    }

    fun stateAgeMs(): Long = clock() - stateSinceMs

    fun rememberDestination(name: String?) {
        activeDestination = name?.takeIf { it.isNotBlank() }
    }

    fun rememberSpoken(text: String) {
        if (text.isNotBlank()) lastSpoken = text
    }

    fun noteUnanswered() {
        unansweredPrompts++
    }

    fun clearUnanswered() {
        unansweredPrompts = 0
    }

    /**
     * True while an asked question is still worth waiting on. Past this the user either
     * did not hear it or has moved on, and holding the microphone open is just a way to
     * misinterpret the next thing they say to somebody else.
     */
    fun isAwaitingAnswer(): Boolean =
        (state == ConversationState.WAITING_FOR_DESTINATION ||
            state == ConversationState.DESTINATION_SELECTION) &&
            stateAgeMs() < ANSWER_WINDOW_MS

    /** True once the ladder is exhausted and the wake word should be required again. */
    fun shouldGiveUpAsking(): Boolean = unansweredPrompts >= MAX_UNANSWERED_PROMPTS

    fun reset() {
        state = ConversationState.IDLE
        stateSinceMs = clock()
        activeDestination = null
        unansweredPrompts = 0
    }

    companion object {
        /**
         * How long an asked question stays open. Long enough to think of a place name and
         * say it — people do not answer instantly, and the previous behaviour of dropping
         * straight back to idle meant the answer arrived to a closed ear.
         */
        const val ANSWER_WINDOW_MS = 15_000L

        /** Ask, reprompt once, then stop. A third attempt is nagging, not helping. */
        const val MAX_UNANSWERED_PROMPTS = 2
    }
}
