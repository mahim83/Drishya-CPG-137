package com.example.drishya.voice

/**
 * Lets a message through the first time, then holds back IDENTICAL repeats for a while.
 *
 * Written for indoor course corrections, which are evaluated on every footstep. Without a
 * gate, a user who had gone the wrong way heard the whole correction re-read roughly twice a
 * second — an unbroken wall of speech that also kept the microphone shut, so they could not
 * even ask for help. That is the worst possible response to somebody who is already lost.
 *
 * The rule that makes it safe: only the SAME sentence waits. Advice that changes is new
 * information — a different turn, a different distance — and is spoken at once. A gate that
 * suppressed by category rather than by content would silence the very correction the user
 * needed, which is the failure mode worth being careful about here.
 */
class RepeatGate(
    private val quietPeriodMs: Long,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private var lastText: String? = null
    private var lastAtMs = 0L

    /**
     * True when [text] should be spoken now. Records it as spoken when it returns true, so
     * callers must not call this speculatively.
     */
    fun allow(text: String): Boolean {
        val now = clock()
        if (text == lastText && now - lastAtMs < quietPeriodMs) return false
        lastText = text
        lastAtMs = now
        return true
    }

    /**
     * Forgets what was said, so the next message is spoken immediately.
     * Called when the situation genuinely changes — the user is back on route, and the next
     * thing to go wrong deserves an answer without waiting out an old cooldown.
     */
    fun reset() {
        lastText = null
        lastAtMs = 0L
    }
}
