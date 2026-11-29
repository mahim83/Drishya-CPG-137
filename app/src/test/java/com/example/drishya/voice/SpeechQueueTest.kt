package com.example.drishya.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The queue decides what a blind user hears and in what order, so these are mostly about
 * the cases where messages COMPETE — which is the situation the old pipeline had no answer
 * for at all, because it had no queue and simply truncated whatever was playing.
 */
class SpeechQueueTest {

    private val t0 = 1_000_000L

    private fun utterance(
        text: String,
        priority: SpeechPriority,
        ttlMs: Long = priority.defaultTtlMs,
        dedupeKey: String? = null
    ) = Utterance(text = text, priority = priority, ttlMs = ttlMs, dedupeKey = dedupeKey)

    @Test
    fun `higher priority is spoken first`() {
        val q = SpeechQueue()
        q.offer(utterance("ambient", SpeechPriority.AMBIENT), t0)
        q.offer(utterance("hazard", SpeechPriority.SAFETY), t0)
        q.offer(utterance("turn left", SpeechPriority.NAVIGATION), t0)

        assertEquals("hazard", q.poll(t0)?.text)
        assertEquals("turn left", q.poll(t0)?.text)
        assertEquals("ambient", q.poll(t0)?.text)
    }

    @Test
    fun `equal priority keeps the order it was asked for`() {
        // A two-part answer must never arrive backwards.
        val q = SpeechQueue()
        q.offer(utterance("Looking for Apollo Pharmacy.", SpeechPriority.DIRECT_ANSWER), t0)
        q.offer(utterance("Going to Apollo Pharmacy, 450 meters away.", SpeechPriority.DIRECT_ANSWER), t0)

        assertEquals("Looking for Apollo Pharmacy.", q.poll(t0)?.text)
        assertEquals("Going to Apollo Pharmacy, 450 meters away.", q.poll(t0)?.text)
    }

    @Test
    fun `nothing is lost merely because something else was speaking`() {
        // The old SpeakerManager DROPPED any request of lower class while busy. An answer
        // to a direct question could be destroyed by an obstacle remark landing first.
        val q = SpeechQueue()
        q.offer(utterance("Chair ahead.", SpeechPriority.OBJECT), t0)
        q.offer(utterance("Apollo Pharmacy is 1.2 kilometers away.", SpeechPriority.DIRECT_ANSWER), t0)

        assertEquals(2, q.size)
        assertEquals("Apollo Pharmacy is 1.2 kilometers away.", q.poll(t0)?.text)
        assertEquals("Chair ahead.", q.poll(t0)?.text)
    }

    // ── Expiry ──

    @Test
    fun `a stale message is dropped rather than spoken late`() {
        val q = SpeechQueue()
        q.offer(utterance("Chair ahead.", SpeechPriority.OBJECT, ttlMs = 4_000L), t0)
        assertNull("a 10-second-old obstacle warning is misinformation", q.poll(t0 + 10_000L))
    }

    @Test
    fun `a safety message expires faster than an answer`() {
        // Deliberate: a hazard warning is a claim about right now, and delivered late it is
        // not cautious but false. An answer the user is standing there waiting for is not.
        assertTrue(
            SpeechPriority.SAFETY.defaultTtlMs < SpeechPriority.DIRECT_ANSWER.defaultTtlMs
        )
    }

    @Test
    fun `an answer still waiting after a few seconds is kept`() {
        val q = SpeechQueue()
        q.offer(utterance("Turn left onto Nehru Road.", SpeechPriority.NAVIGATION), t0)
        assertNotNull(q.poll(t0 + 5_000L))
    }

    // ── Duplicate suppression ──

    @Test
    fun `the same news queued twice is only said once`() {
        val q = SpeechQueue()
        assertEquals(Admission.ACCEPTED, q.offer(utterance("Chair ahead.", SpeechPriority.OBJECT), t0))
        assertEquals(
            Admission.DROPPED_IDENTICAL,
            q.offer(utterance("Chair ahead.", SpeechPriority.OBJECT), t0)
        )
        assertEquals(1, q.size)
    }

    @Test
    fun `a keyed update replaces the older one instead of both being spoken`() {
        val q = SpeechQueue()
        q.offer(utterance("Chair, 3 meters.", SpeechPriority.OBJECT, dedupeKey = "chair"), t0)
        val second = q.offer(
            utterance("Chair, 1 meter.", SpeechPriority.OBJECT, dedupeKey = "chair"),
            t0 + 500L
        )

        assertEquals(Admission.REPLACED_DUPLICATE, second)
        assertEquals(1, q.size)
        assertEquals("Chair, 1 meter.", q.poll(t0 + 600L)?.text)
    }

    // ── Barge-in ──

    @Test
    fun `the user speaking clears the backlog beneath them`() {
        // Answering a command and then reciting the commentary that was queued behind it is
        // indistinguishable from having ignored the interruption.
        val q = SpeechQueue()
        q.offer(utterance("Chair ahead.", SpeechPriority.OBJECT), t0)
        q.offer(utterance("Rahul is nearby.", SpeechPriority.PERSON), t0)
        q.offer(utterance("Continue straight.", SpeechPriority.NAVIGATION), t0)
        q.offer(utterance("Obstacle.", SpeechPriority.SAFETY), t0)

        val dropped = q.dropBelow(SpeechPriority.NAVIGATION)

        assertEquals(2, dropped)
        assertEquals("Obstacle.", q.poll(t0)?.text)
        assertEquals("Continue straight.", q.poll(t0)?.text)
        assertTrue(q.isEmpty())
    }

    @Test
    fun `stop clears everything, including what was waiting`() {
        val q = SpeechQueue()
        q.offer(utterance("one", SpeechPriority.SAFETY), t0)
        q.offer(utterance("two", SpeechPriority.NAVIGATION), t0)
        assertEquals(2, q.clear())
        assertTrue(q.isEmpty())
    }

    @Test
    fun `an overtaken message can be withdrawn by key`() {
        val q = SpeechQueue()
        q.offer(utterance("Still reading. One moment.", SpeechPriority.READING, dedupeKey = "ocr_slow"), t0)
        q.offer(utterance("I can read this: Emergency Exit.", SpeechPriority.READING), t0)

        assertEquals(1, q.removeByKey("ocr_slow"))
        assertEquals("I can read this: Emergency Exit.", q.poll(t0)?.text)
    }

    // ── Overflow ──

    @Test
    fun `a flood of chatter cannot push out a safety message`() {
        val q = SpeechQueue(maxSize = 3)
        q.offer(utterance("hazard", SpeechPriority.SAFETY), t0)
        q.offer(utterance("nav", SpeechPriority.NAVIGATION), t0)
        q.offer(utterance("object", SpeechPriority.OBJECT), t0)

        // Queue is full; this one is less important than everything in it.
        assertEquals(
            Admission.DROPPED_OVERFLOW,
            q.offer(utterance("ambient", SpeechPriority.AMBIENT), t0)
        )
        assertEquals("hazard", q.poll(t0)?.text)
    }

    @Test
    fun `an important message displaces the least important one when full`() {
        val q = SpeechQueue(maxSize = 2)
        q.offer(utterance("ambient", SpeechPriority.AMBIENT), t0)
        q.offer(utterance("object", SpeechPriority.OBJECT), t0)
        q.offer(utterance("hazard", SpeechPriority.SAFETY), t0)

        assertEquals(2, q.size)
        assertEquals("hazard", q.poll(t0)?.text)
        assertEquals("object", q.poll(t0)?.text)
    }

    @Test
    fun `an empty queue simply has nothing to say`() {
        val q = SpeechQueue()
        assertNull(q.poll(t0))
        assertNull(q.peek(t0))
        assertTrue(q.isEmpty())
    }

    // ── Interrupting what is already playing ──

    @Test
    fun `an interrupting message cuts off lower-priority speech`() {
        val turn = Utterance("Turn left now.", SpeechPriority.NAVIGATION, interrupts = true)
        assertTrue(SpeechQueue.mayInterrupt(playing = SpeechPriority.OBJECT, incoming = turn))
    }

    @Test
    fun `an interrupting message never cuts off a safety warning`() {
        // "Turn left now" must wait for "step down ahead" to finish, not truncate it.
        val turn = Utterance("Turn left now.", SpeechPriority.NAVIGATION, interrupts = true)
        assertEquals(false, SpeechQueue.mayInterrupt(playing = SpeechPriority.SAFETY, incoming = turn))
    }

    @Test
    fun `a message that does not ask to interrupt never does`() {
        val calm = Utterance("On track.", SpeechPriority.NAVIGATION)
        assertEquals(false, SpeechQueue.mayInterrupt(playing = SpeechPriority.AMBIENT, incoming = calm))
    }

    @Test
    fun `interrupting silence is trivially allowed`() {
        val answer = Utterance("Yes?", SpeechPriority.DIRECT_ANSWER, interrupts = true)
        assertTrue(SpeechQueue.mayInterrupt(playing = null, incoming = answer))
    }

    // ── An answer cut off by a hazard is finished afterwards ──

    @Test
    fun `an answer cut off by a safety warning is said again after it`() {
        // Field report: asking a question, an obstacle was announced mid-answer and the
        // answer was simply gone. The warning still cuts in; the answer comes back.
        val answer = Utterance("The Prime Minister of India is Narendra Modi.", SpeechPriority.DIRECT_ANSWER)
        val hazard = Utterance("Step ahead.", SpeechPriority.SAFETY, interrupts = true)
        val resumed = SpeechQueue.resumeAfterInterruption(cut = answer, by = hazard)
        assertNotNull(resumed)
        assertEquals(answer.text, resumed!!.text)
        assertEquals(SpeechPriority.DIRECT_ANSWER, resumed.priority)
        assertEquals(false, resumed.interrupts)
        // Queued behind the warning: safety outranks it, so it plays next, not first.
        val q = SpeechQueue()
        q.offer(resumed, t0)
        q.offer(utterance("Step ahead.", SpeechPriority.SAFETY), t0)
        assertEquals("Step ahead.", q.poll(t0)!!.text)
        assertEquals(answer.text, q.poll(t0)!!.text)
    }

    @Test
    fun `reading and route guidance are also resumed after a hazard`() {
        val hazard = Utterance("Step ahead.", SpeechPriority.SAFETY, interrupts = true)
        assertNotNull(SpeechQueue.resumeAfterInterruption(Utterance("I can read this: EXIT", SpeechPriority.READING), hazard))
        assertNotNull(SpeechQueue.resumeAfterInterruption(Utterance("In 30 meters, turn left.", SpeechPriority.NAVIGATION), hazard))
    }

    @Test
    fun `commentary is not replayed, and nothing is when the user moved on`() {
        val hazard = Utterance("Step ahead.", SpeechPriority.SAFETY, interrupts = true)
        assertNull(SpeechQueue.resumeAfterInterruption(Utterance("Chair ahead.", SpeechPriority.OBJECT), hazard))
        // The user's own new command cut the old answer: they don't want it back.
        val newAnswer = Utterance("Yes?", SpeechPriority.DIRECT_ANSWER, interrupts = true)
        assertNull(SpeechQueue.resumeAfterInterruption(Utterance("Old answer.", SpeechPriority.DIRECT_ANSWER), newAnswer))
    }

    @Test
    fun `the resumed answer keeps its follow-up action`() {
        var ran = false
        val answer = Utterance("Answer.", SpeechPriority.DIRECT_ANSWER, onDone = { ran = true })
        val resumed = SpeechQueue.resumeAfterInterruption(answer, Utterance("Step.", SpeechPriority.SAFETY, interrupts = true))!!
        resumed.onDone!!.invoke()
        assertTrue(ran)
    }
}
