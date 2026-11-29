package com.example.drishya.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the user hears from the assistant: no links, no markdown, not a monologue. */
class AssistantReplyTest {

    @Test
    fun `source citations from web search are never read aloud`() {
        // Real shape of a web-search answer (field test, 29 Nov 2026).
        val raw = "At least 13 people were killed in a road accident in Ramgarh on November 29, 2026. " +
            "([indianexpress.com](https://indianexpress.com/article/india/today-india-breaking-news))"
        assertEquals(
            "At least 13 people were killed in a road accident in Ramgarh on November 29, 2026.",
            AssistantReply.forSpeech(raw)
        )
    }

    @Test
    fun `inline links keep their words and lose their address`() {
        assertEquals(
            "See the official site for details.",
            AssistantReply.forSpeech("See the [official site](https://example.com) for details.")
        )
    }

    @Test
    fun `bare addresses and markdown are dropped`() {
        assertEquals(
            "Delhi is the capital of India.",
            AssistantReply.forSpeech("**Delhi** is the capital of India. https://x.org/page")
        )
    }

    @Test
    fun `a long answer is cut at a sentence`() {
        val long = (1..60).joinToString(" ") { "Fact number $it is true." }
        val spoken = AssistantReply.forSpeech(long)
        assertTrue(spoken.length <= AssistantReply.MAX_SPOKEN_CHARS)
        assertTrue(spoken.endsWith("."))
    }

    @Test
    fun `failures say what to do`() {
        assertEquals(
            "I can't answer questions right now, I'm offline.",
            AssistantReply.failure(AssistantReply.Reason.OFFLINE)
        )
        assertEquals(
            "I couldn't get an answer this time. Please ask again.",
            AssistantReply.failure(AssistantReply.Reason.FAILED)
        )
    }

    @Test
    fun `follow-up memory keeps only the last few exchanges`() {
        val memory = AssistantReply.Memory(maxTurns = 4, clock = { 0L })
        repeat(5) { memory.add("q$it", "a$it") }
        val h = memory.history(nowMs = 0L)
        assertEquals(4, h.size)
        assertEquals("q3", h[0].second)
        assertEquals("a4", h[3].second)
    }

    @Test
    fun `follow-up memory is forgotten after a quiet spell`() {
        var now = 0L
        val memory = AssistantReply.Memory(maxTurns = 6, clock = { now })
        memory.add("who is the prime minister", "Narendra Modi.")
        now += AssistantReply.Memory.FORGET_AFTER_MS + 1
        assertTrue(memory.history(nowMs = now).isEmpty())
    }
}
