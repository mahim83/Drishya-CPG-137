package com.example.drishya.assistant

/**
 * The pure half of the general assistant: shaping answers for speech, failure lines, and a
 * short follow-up memory. JVM-tested (AssistantReplyTest).
 */
object AssistantReply {

    /** About 40 seconds of speech: a spoken answer longer than that stops being heard. */
    const val MAX_SPOKEN_CHARS = 600

    enum class Reason { OFFLINE, NOT_SIGNED_IN, QUOTA, FAILED }

    /** "([site](https://…))" — a web-search citation. Dropped whole. */
    private val CITATION = Regex("""\s*\(\[[^\]]*]\([^)]*\)\)""")
    /** "[words](https://…)" — keep the words. */
    private val LINK = Regex("""\[([^\]]*)]\([^)]*\)""")
    private val BARE_URL = Regex("""\s*https?://\S+""")
    private val BULLET = Regex("""^\s*(?:[-*•]|\d+[.)])\s+""")

    fun forSpeech(raw: String): String {
        var text = CITATION.replace(raw, "")
        text = LINK.replace(text) { it.groupValues[1] }
        text = BARE_URL.replace(text, "")
        text = text.lines()
            .map { it.replace("**", "").replace("__", "").replace("`", "").replace("#", "") }
            .map { BULLET.replace(it, "").trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ") { if (it.last() in ".!?:") it else "$it." }
            .replace(Regex("""\s+"""), " ")
            .replace(" .", ".")
            .trim()
        if (text.length > MAX_SPOKEN_CHARS) {
            val head = text.substring(0, MAX_SPOKEN_CHARS)
            val cut = maxOf(head.lastIndexOf(". "), head.lastIndexOf("! "), head.lastIndexOf("? "))
            text = if (cut > 0) head.substring(0, cut + 1) else head.substringBeforeLast(' ') + "."
        }
        return text
    }

    fun failure(reason: Reason): String = when (reason) {
        Reason.OFFLINE -> "I can't answer questions right now, I'm offline."
        Reason.NOT_SIGNED_IN -> "I can't answer questions until you sign in to Drishya."
        Reason.QUOTA -> "I've reached today's limit for questions. Please try again tomorrow."
        Reason.FAILED -> "I couldn't get an answer this time. Please ask again."
    }

    /** Firebase Functions error code name → reason (null = no network at all). */
    fun reasonFor(codeName: String?): Reason = when (codeName) {
        null, "UNAVAILABLE", "DEADLINE_EXCEEDED", "CANCELLED", "UNKNOWN" -> Reason.OFFLINE
        "RESOURCE_EXHAUSTED" -> Reason.QUOTA
        "UNAUTHENTICATED", "PERMISSION_DENIED" -> Reason.NOT_SIGNED_IN
        else -> Reason.FAILED
    }

    /**
     * The last few exchanges, so a follow-up ("and tomorrow?") makes sense. Forgotten after a
     * quiet spell: a question asked an hour later is a new conversation, and carrying the
     * old one along would colour the answer.
     */
    class Memory(
        private val maxTurns: Int = 6,
        private val clock: () -> Long = { System.currentTimeMillis() }
    ) {
        private val turns = ArrayDeque<Pair<String, String>>()
        private var lastAt = 0L

        @Synchronized
        fun add(question: String, answer: String) {
            turns.addLast("user" to question)
            turns.addLast("assistant" to answer)
            while (turns.size > maxTurns) turns.removeFirst()
            lastAt = clock()
        }

        /** (role, text) pairs, oldest first; empty once the conversation has gone quiet. */
        @Synchronized
        fun history(nowMs: Long = clock()): List<Pair<String, String>> {
            if (turns.isEmpty() || nowMs - lastAt > FORGET_AFTER_MS) {
                turns.clear()
                return emptyList()
            }
            return turns.toList()
        }

        companion object {
            const val FORGET_AFTER_MS = 5 * 60_000L
        }
    }
}
