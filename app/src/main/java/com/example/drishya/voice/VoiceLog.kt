package com.example.drishya.voice

import android.util.Log

/**
 * Structured trace of the voice pipeline, for developers only.
 *
 * The user this app is for cannot see a screen, so every diagnostic has to be silent — none
 * of this is ever spoken. What it buys is the ability to answer "why did it do that?" after
 * a walk, which was previously impossible: the old logs recorded the final token and nothing
 * about how it was reached, so a misfire left no evidence of whether recognition, the wake
 * gate, classification or dispatch was at fault.
 *
 * Kept in a bounded ring buffer so a long session cannot grow without limit.
 */
object VoiceLog {

    /** Which stage of the pipeline an entry came from. */
    enum class Stage {
        HEARD,          // raw ASR text and its alternatives
        WAKE,           // wake-word decision
        INTENT,         // classification result
        STATE,          // conversation state transition
        ACTION,         // dispatched command
        SPEAK,          // TTS request enqueued
        SPOKEN,         // TTS finished
        INTERRUPT,      // something cut speech short, and why
        API,            // external call outcome (Vision, Places, Routes)
        FAILURE
    }

    data class Entry(
        val atMs: Long,
        val stage: Stage,
        val state: ConversationState,
        val detail: String
    )

    private const val TAG = "DrishyaVoice"
    private const val CAPACITY = 200

    private val entries = ArrayDeque<Entry>(CAPACITY)

    @Volatile
    var currentState: ConversationState = ConversationState.IDLE

    fun record(stage: Stage, detail: String, state: ConversationState = currentState) {
        val entry = Entry(System.currentTimeMillis(), stage, state, detail)
        synchronized(entries) {
            if (entries.size >= CAPACITY) entries.removeFirst()
            entries.addLast(entry)
        }
        when (stage) {
            Stage.FAILURE -> Log.w(TAG, "[${state.name}] ${stage.name}: $detail")
            else -> Log.d(TAG, "[${state.name}] ${stage.name}: $detail")
        }
    }

    /** Newest last. For dumping into a bug report or the developer log screen. */
    fun snapshot(): List<Entry> = synchronized(entries) { entries.toList() }

    fun clear() = synchronized(entries) { entries.clear() }
}
