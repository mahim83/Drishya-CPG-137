package com.example.drishya.speech

import com.example.drishya.voice.IntentClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The fast path acts on a partial transcription once it stops changing, instead of waiting
 * out the recogniser's silence timeout — roughly a second off every command.
 *
 * The danger is obvious: a PREFIX of a longer command must never fire the shorter one.
 * "Stop" acted on while someone is part-way through "stop mapping" would cancel their route
 * instead of saving the map they had just spent ten minutes walking.
 *
 * These run realistic partial streams through the REAL classifier. They used to run them
 * through a private copy of the regexes, which is worse than useless — the copies were
 * correct while the shipped patterns were not, so the suite stayed green through four
 * commands being completely dead in production.
 */
class PartialSettleTest {

    /**
     * What the fast path would fire on, given a stream of partials.
     *
     * Only the LAST partial matters: every new one resets the settle timer, so an earlier
     * prefix never survives long enough to be acted on. That is the entire safety argument,
     * and modelling it explicitly is the point of these tests.
     */
    private fun firesOn(partials: List<String>): String? {
        val settled = partials.lastOrNull() ?: return null
        val token = IntentClassifier.classify(settled)
        if (token in IntentClassifier.UNRESOLVED_TOKENS) return null
        return if (safeToActOnPartial(token)) token else null
    }

    /**
     * Mirrors VoiceIntentManager.isSafeToActOnPartial — the rule for which tokens may be
     * acted on before the user has finished speaking.
     */
    private fun safeToActOnPartial(token: String): Boolean =
        token != IntentClassifier.NAVIGATE_NO_TARGET &&
            !token.startsWith(IntentClassifier.PLACE_QUERY_PREFIX)

    @Test
    fun `a settled command fires immediately`() {
        assertEquals("START_MAPPING", firesOn(listOf("start", "start map", "start mapping")))
    }

    @Test
    fun `an unfinished prefix does not fire the wrong command`() {
        // Mid-way through "stop mapping". The bare "stop" never gets to settle.
        assertEquals("FINISH_MAPPING", firesOn(listOf("stop", "stop map", "stop mapping")))
    }

    @Test
    fun `stop object detection is not truncated to plain stop`() {
        assertEquals("MUTE_OBJECTS", firesOn(listOf("stop", "stop object", "stop object detection")))
    }

    @Test
    fun `a bare stop that really is a stop still works`() {
        assertEquals("STOP", firesOn(listOf("stop")))
    }

    @Test
    fun `nothing recognisable fires nothing, leaving the recogniser to finish`() {
        assertNull(firesOn(listOf("uh", "uhm", "so anyway")))
    }

    @Test
    fun `the destructive and safe mapping commands are never crossed`() {
        assertEquals("FINISH_MAPPING", firesOn(listOf("save", "save the", "save the map")))
        assertEquals("CANCEL_MAPPING", firesOn(listOf("discard", "discard the map")))
    }

    @Test
    fun `an unfinished destination request never asks where you want to go`() {
        // The field report: "Hey Drishya, take me to classroom" was answered with "Where
        // would you like to go?" — the recogniser had streamed "take me to", which parses
        // as NAVIGATE_NO_TARGET, and the fast path acted on it while the user was still
        // saying the room name.
        assertEquals(
            IntentClassifier.NAVIGATE_NO_TARGET,
            IntentClassifier.classify("take me to")
        )
        assertNull(
            "acting on this is guaranteed wrong: it MEANS the sentence is unfinished",
            firesOn(listOf("take me", "take me to"))
        )
    }

    @Test
    fun `a free-form place name is left to the recogniser to finish`() {
        // "Take me to Connaught" parses perfectly while the user is still saying
        // "Connaught Place", and there is no way to know a name has ended. A truncated
        // destination walks somebody to the wrong place.
        assertNull(firesOn(listOf("take me to Connaught")))
        assertNull(firesOn(listOf("take me to Connaught Place")))
    }

    @Test
    fun `closed-vocabulary commands still take the fast path`() {
        // The whole point of the fast path — these are complete the moment they match.
        assertEquals("WASHROOM", firesOn(listOf("bathroom")))
        assertEquals("STOP", firesOn(listOf("stop")))
        assertEquals("FINISH_MAPPING", firesOn(listOf("stop", "stop mapping")))
    }

    @Test
    fun `marking stays fast, because a wrong name costs one repeat`() {
        val token = firesOn(listOf("mark kitchen"))
        assertEquals("${IntentClassifier.MARK_PLACE_PREFIX}kitchen", token)
    }
}
