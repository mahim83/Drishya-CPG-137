package com.example.drishya.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The conversation is the part a blind user actually experiences, so these read as scripts:
 * what is said, and what Drishya must make of it given what it had just said itself.
 *
 * The pipeline this replaces had one bit of conversational memory — a boolean for whether
 * the next microphone session should skip the wake word — and classified every phrase
 * against the same flat table regardless. So "navigate" was met with "I did not understand",
 * and an answer to a question Drishya had just asked was heard as unrecognised speech.
 */
class ConversationFlowTest {

    private var now = 1_000_000L
    private val context = ConversationContext { now }

    private fun classify(text: String, state: ConversationState) =
        IntentClassifier.classifyInState(text, state)

    // ── Answering a question ──

    @Test
    fun `a bare place name answers the destination question`() {
        // Drishya: "Where would you like to go?"  User: "Apollo Pharmacy."
        assertEquals(
            "${IntentClassifier.PLACE_QUERY_PREFIX}Apollo Pharmacy",
            classify("Apollo Pharmacy", ConversationState.WAITING_FOR_DESTINATION)
        )
    }

    @Test
    fun `the same bare place name is ignored when nothing was asked`() {
        // Idle, no question outstanding: this is a phrase overheard, not a command.
        assertEquals(
            IntentClassifier.UNKNOWN,
            classify("Apollo Pharmacy", ConversationState.IDLE)
        )
    }

    @Test
    fun `a command still wins over the answer slot`() {
        // Someone who says "stop" while being asked where they want to go means STOP. An
        // answer slot that swallowed it would be dangerous, not merely annoying.
        assertEquals("STOP", classify("stop", ConversationState.WAITING_FOR_DESTINATION))
        assertEquals("REPEAT", classify("repeat", ConversationState.WAITING_FOR_DESTINATION))
        assertEquals(
            "READ_TEXT",
            classify("read the sign", ConversationState.WAITING_FOR_DESTINATION)
        )
    }

    @Test
    fun `hesitation is never taken for a destination`() {
        // Walking someone toward a search result for the word "um" is a real failure mode
        // once any unrecognised phrase counts as an answer.
        for (noise in listOf("um", "uh", "hmm", "okay", "yeah")) {
            assertEquals(noise, IntentClassifier.UNKNOWN, classify(noise, ConversationState.WAITING_FOR_DESTINATION))
        }
    }

    @Test
    fun `a numbered choice is understood while a list is open`() {
        assertEquals(
            "${IntentClassifier.PICK_RESULT_PREFIX}2",
            classify("number two", ConversationState.DESTINATION_SELECTION)
        )
    }

    @Test
    fun `marking a room takes the word mark`() {
        assertEquals(
            "${IntentClassifier.MARK_PLACE_PREFIX}Kitchen",
            classify("mark Kitchen", ConversationState.MAPPING)
        )
    }

    @Test
    fun `a bare room name is never written into the map`() {
        // The recording used to name anything it could not otherwise place, so every
        // misheard command and every overheard sentence became a room — and standing on a
        // place already marked, the recorder answered "back at bedroom, loop closed" while
        // the walk was still running. Nothing reaches the map now without the keyword.
        assertFalse(
            classify("Kitchen", ConversationState.MAPPING)
                .startsWith(IntentClassifier.MARK_PLACE_PREFIX)
        )
        assertFalse(
            classify("save mapping please now", ConversationState.MAPPING)
                .startsWith(IntentClassifier.MARK_PLACE_PREFIX)
        )
    }

    // ── Which states listen without the wake word ──

    @Test
    fun `a question in progress is answered without saying the name again`() {
        assertTrue(ConversationState.WAITING_FOR_DESTINATION.acceptsFollowUp)
        assertTrue(ConversationState.DESTINATION_SELECTION.acceptsFollowUp)
        assertTrue(ConversationState.LISTENING.acceptsFollowUp)
        assertTrue(ConversationState.MAPPING.acceptsFollowUp)
    }

    @Test
    fun `an open ear during a walk would let overheard talk cancel it`() {
        // A route is long and the user is out among other people. Requiring the wake word
        // here is the difference between a working assistant and one that abandons journeys
        // because somebody nearby said "stop".
        assertFalse(ConversationState.NAVIGATING.acceptsFollowUp)
        assertFalse(ConversationState.IDLE.acceptsFollowUp)
        assertFalse(ConversationState.SLEEPING.acceptsFollowUp)
    }

    @Test
    fun `follow-up speech is accepted without the wake word only where it makes sense`() {
        assertEquals(
            "${IntentClassifier.PLACE_QUERY_PREFIX}Apollo Pharmacy",
            IntentClassifier.resolveToken(
                "Apollo Pharmacy",
                requireWakeWord = true,
                followUpOpen = true,
                state = ConversationState.WAITING_FOR_DESTINATION
            )
        )
        assertEquals(
            "NO_WAKE_WORD",
            IntentClassifier.resolveToken(
                "Apollo Pharmacy",
                requireWakeWord = true,
                followUpOpen = false,
                state = ConversationState.IDLE
            )
        )
    }


    // ── Recording must never be hijacked into navigation ──

    @Test
    fun `mark plus a room name marks it, whatever the fixed vocabulary says`() {
        // "washroom", "stairs", "garden" and "bedroom" are all destinations in the fixed
        // vocabulary, so without the keyword winning first they would start a journey and
        // abandon the recording mid-walk.
        for (room in listOf("washroom", "stairs", "garden", "bedroom", "kitchen")) {
            assertEquals(
                room,
                "${IntentClassifier.MARK_PLACE_PREFIX}$room",
                classify("mark $room", ConversationState.MAPPING)
            )
        }
    }

    @Test
    fun `the same room name outside recording is still a destination`() {
        assertEquals("WASHROOM", classify("washroom", ConversationState.IDLE))
        assertEquals("STAIRS", classify("stairs", ConversationState.NAVIGATING))
    }

    @Test
    fun `marking needs no wake word, but a bare room name marks nothing`() {
        // Mapping mode accepts speech unaddressed, so the keyword is what stops a passer-by
        // saying "stairs" from writing a room into somebody's map.
        assertEquals(
            "${IntentClassifier.MARK_PLACE_PREFIX}washroom",
            IntentClassifier.resolveToken(
                "mark washroom",
                requireWakeWord = true,
                mappingMode = true,
                followUpOpen = true,
                state = ConversationState.MAPPING
            )
        )
        assertFalse(
            IntentClassifier.resolveToken(
                "washroom",
                requireWakeWord = true,
                mappingMode = true,
                followUpOpen = true,
                state = ConversationState.MAPPING
            ).startsWith(IntentClassifier.MARK_PLACE_PREFIX)
        )
    }

    @Test
    fun `explicit navigation phrasing is left intact for the service to refuse`() {
        // "Take me to" is unambiguous, so it is not silently reinterpreted as a mark —
        // the service answers it, explaining that a recording is running.
        assertEquals("WASHROOM", classify("take me to the washroom", ConversationState.MAPPING))
    }

    @Test
    fun `mapping controls keep working while recording`() {
        assertEquals("FINISH_MAPPING", classify("stop mapping", ConversationState.MAPPING))
        assertEquals("CANCEL_MAPPING", classify("discard mapping", ConversationState.MAPPING))
        assertEquals("MAPPING_STATUS", classify("how many places", ConversationState.MAPPING))
        assertEquals("STOP", classify("stop", ConversationState.MAPPING))
        assertEquals("READ_TEXT", classify("read this", ConversationState.MAPPING))
    }

    @Test
    fun `commands are never mistaken for destinations`() {
        // isDestination inverts COMMAND_TOKENS, so a command missing from that list would
        // silently become a place to walk to during a recording.
        for (token in IntentClassifier.COMMAND_TOKENS) {
            assertFalse(token, IntentClassifier.isDestination(token))
        }
        assertTrue(IntentClassifier.isDestination("WASHROOM"))
        assertTrue(IntentClassifier.isDestination("SOME_RECORDED_ROOM_ID"))
        assertTrue(IntentClassifier.isDestination("${IntentClassifier.PLACE_QUERY_PREFIX}pharmacy"))
        assertFalse(IntentClassifier.isDestination("${IntentClassifier.MARK_PLACE_PREFIX}kitchen"))
    }

    // ── The unanswered-question ladder ──

    @Test
    fun `an asked question stays open long enough to think of an answer`() {
        context.transition(ConversationState.WAITING_FOR_DESTINATION)
        now += 5_000L
        assertTrue("people do not answer instantly", context.isAwaitingAnswer())
    }

    @Test
    fun `an unanswered question eventually closes rather than listening forever`() {
        context.transition(ConversationState.WAITING_FOR_DESTINATION)
        now += ConversationContext.ANSWER_WINDOW_MS + 1
        assertFalse(context.isAwaitingAnswer())
    }

    @Test
    fun `Drishya asks, reprompts once, then hands back to the wake word`() {
        context.transition(ConversationState.WAITING_FOR_DESTINATION)

        context.noteUnanswered()
        assertFalse("one silence earns a reprompt", context.shouldGiveUpAsking())

        context.noteUnanswered()
        assertTrue("a third attempt is nagging, not helping", context.shouldGiveUpAsking())
    }

    @Test
    fun `answering resets the ladder`() {
        context.transition(ConversationState.WAITING_FOR_DESTINATION)
        context.noteUnanswered()
        context.clearUnanswered()
        assertFalse(context.shouldGiveUpAsking())
    }

    @Test
    fun `leaving the question behind clears the ladder`() {
        context.transition(ConversationState.WAITING_FOR_DESTINATION)
        context.noteUnanswered()
        context.transition(ConversationState.NAVIGATING)
        assertEquals(0, context.unansweredPrompts)
    }

    // ── Context that survives between turns ──

    @Test
    fun `the destination under discussion is remembered for follow-ups`() {
        context.rememberDestination("Apollo Pharmacy")
        context.transition(ConversationState.NAVIGATING)
        // "How far?" needs no subject because the conversation still has one.
        assertEquals("Apollo Pharmacy", context.activeDestination)
    }

    @Test
    fun `stopping forgets the destination so a later follow-up has no stale subject`() {
        context.rememberDestination("Apollo Pharmacy")
        context.rememberDestination(null)
        assertEquals(null, context.activeDestination)
    }

    @Test
    fun `the last informative sentence is kept verbatim for repeat`() {
        context.rememberSpoken("Turn left onto Nehru Road in 30 meters.")
        context.rememberSpoken("")
        assertEquals(
            "an empty message must not erase what the user asked to hear again",
            "Turn left onto Nehru Road in 30 meters.",
            context.lastSpoken
        )
    }

    @Test
    fun `a fresh conversation starts idle and knows nothing`() {
        context.rememberDestination("Somewhere")
        context.transition(ConversationState.NAVIGATING)
        context.reset()
        assertEquals(ConversationState.IDLE, context.state)
        assertEquals(null, context.activeDestination)
    }
}
