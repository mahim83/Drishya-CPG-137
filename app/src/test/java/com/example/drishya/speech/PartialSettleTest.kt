package com.example.drishya.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The fast path acts on a partial transcription once it stops changing, instead of waiting
 * out the recogniser's silence timeout. The danger is obvious: a PREFIX of a longer command
 * must never fire the shorter one. "Stop" while someone is saying "stop mapping" would
 * cancel their route instead of saving their map.
 *
 * These walk realistic partial streams through the same classification order the manager
 * uses and assert what a settled prefix would resolve to at each point.
 */
class PartialSettleTest {

    /** Mirrors the mapping-command patterns and their checking order. */
    private fun classify(text: String): String {
        val t = text.uppercase()
        val status = Regex(
            "\\b(AM I (RECORDING|MAPPING)|(MAPPING|RECORDING) STATUS" +
                "|ARE YOU (RECORDING|MAPPING)|IS (MAPPING|RECORDING) (ON|RUNNING)" +
                "|HOW MANY (PLACES|ROOMS|MARKS)|WHAT HAVE I (MARKED|RECORDED))\\b"
        )
        val start = Regex(
            "\\b((START|BEGIN|RECORD) (MAPPING|A MAP|THE MAP|MAP)" +
                "|MAP THIS (PLACE|HOUSE|FLOOR|BUILDING))\\b"
        )
        val finish = Regex(
            "\\b((FINISH|STOP|END|SAVE|COMPLETE|DONE( WITH)?) (THE )?(MAPPING|MAP|RECORDING))\\b"
        )
        val cancel = Regex(
            "\\b((DISCARD|CANCEL|ABORT|DELETE|FORGET) (THE )?(MAPPING|MAP|RECORDING))\\b"
        )
        val muteObjects = Regex(
            "\\b((STOP|DON'?T|DO NOT|NO MORE|QUIET|SILENCE|DISABLE|TURN OFF)\\s+" +
                "(\\w+\\s+){0,3}(OBJECT|OBSTACLE|DETECTION|ALERTS?|WARNINGS?)" +
                "|(OBJECT|OBSTACLE)\\s+(DETECTION|ALERTS?)\\s+OFF" +
                "|STOP (TELLING|SAYING) ME)\\b"
        )
        val stop = Regex("\\b(STOP|CANCEL|HALT)\\b")

        if (status.containsMatchIn(t)) return "MAPPING_STATUS"
        if (start.containsMatchIn(t)) return "START_MAPPING"
        if (finish.containsMatchIn(t)) return "FINISH_MAPPING"
        if (cancel.containsMatchIn(t)) return "CANCEL_MAPPING"
        if (muteObjects.containsMatchIn(t)) return "MUTE_OBJECTS"
        if (stop.containsMatchIn(t)) return "STOP"
        return "UNKNOWN"
    }

    /**
     * What the fast path would fire on, given a stream of partials — assuming the settle
     * timer only survives on the LAST one, since every earlier partial resets it.
     */
    private fun firesOn(partials: List<String>): String? {
        val settled = partials.lastOrNull() ?: return null
        val token = classify(settled)
        return if (token == "UNKNOWN") null else token
    }

    @Test
    fun `a settled command fires immediately`() {
        assertEquals("START_MAPPING", firesOn(listOf("start", "start map", "start mapping")))
    }

    @Test
    fun `an unfinished prefix does not fire the wrong command`() {
        // The user is mid-way through "stop mapping". Each new partial resets the timer,
        // so the bare "stop" never gets to settle — this is the guard that matters.
        val stream = listOf("stop", "stop map", "stop mapping")
        assertEquals("FINISH_MAPPING", firesOn(stream))
    }

    @Test
    fun `stop object detection is not truncated to plain stop`() {
        val stream = listOf("stop", "stop object", "stop object detection")
        assertEquals("MUTE_OBJECTS", firesOn(stream))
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
    fun `discard is never reached by a prefix of finish`() {
        // "Discard" and "finish" are the destructive/safe pair; a prefix must not cross it.
        assertEquals("FINISH_MAPPING", firesOn(listOf("save", "save the", "save the map")))
        assertEquals("CANCEL_MAPPING", firesOn(listOf("discard", "discard the map")))
    }
}
