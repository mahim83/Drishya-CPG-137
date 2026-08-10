package com.example.drishya.speech

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Anything meaning "I'm done" SAVES — including "stop", the word people reach for most.
 * Only explicitly destructive words discard.
 *
 * The two outcomes are not symmetric: a wrongly-saved map is deleted in one tap, but a
 * wrongly-discarded walk has to be walked again. So the common phrasing must land on the
 * recoverable side, and which word means which is worth pinning by test rather than
 * leaving to whoever next edits a regex.
 */
class MappingCommandClassificationTest {

    /** Mirrors VoiceIntentManager's mapping patterns and their checking order. */
    private object Patterns {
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
        val undo = Regex("\\b(UNDO|RESTORE (THE )?(RECORDING|MAP)|BRING (IT|THAT) BACK)\\b")
    }

    private fun classify(text: String): String {
        val t = text.uppercase()
        if (Patterns.status.containsMatchIn(t)) return "MAPPING_STATUS"
        if (Patterns.start.containsMatchIn(t)) return "START_MAPPING"
        if (Patterns.finish.containsMatchIn(t)) return "FINISH_MAPPING"
        if (Patterns.cancel.containsMatchIn(t)) return "CANCEL_MAPPING"
        if (Patterns.undo.containsMatchIn(t)) return "UNDO_CANCEL_MAPPING"
        return "OTHER"
    }

    @Test
    fun `stop mapping saves, it does not throw the walk away`() {
        assertEquals("FINISH_MAPPING", classify("stop mapping"))
        assertEquals("FINISH_MAPPING", classify("stop the recording"))
        assertEquals("FINISH_MAPPING", classify("stop the map"))
    }

    @Test
    fun `only explicitly destructive words discard`() {
        for (phrase in listOf(
            "discard the map", "discard mapping", "cancel mapping",
            "cancel the recording", "abort mapping", "delete the recording",
            "forget the map"
        )) {
            assertEquals("$phrase should discard", "CANCEL_MAPPING", classify(phrase))
        }
    }

    @Test
    fun `every done-with-it phrasing commits the map`() {
        for (phrase in listOf(
            "finish mapping", "stop mapping", "save the map", "done with mapping",
            "end the recording", "complete the map"
        )) {
            assertEquals("$phrase should save", "FINISH_MAPPING", classify(phrase))
        }
    }

    @Test
    fun `starting is never confused with stopping`() {
        assertEquals("START_MAPPING", classify("start mapping"))
        assertEquals("START_MAPPING", classify("begin the map"))
        assertEquals("START_MAPPING", classify("map this building"))
    }

    @Test
    fun `asking about state does not change it`() {
        // "am I mapping" must not start a recording it was only enquiring about.
        assertEquals("MAPPING_STATUS", classify("am I mapping"))
        assertEquals("MAPPING_STATUS", classify("how many places"))
        assertEquals("MAPPING_STATUS", classify("what have I marked"))
    }

    @Test
    fun `undo is recognised after an accidental stop`() {
        assertEquals("UNDO_CANCEL_MAPPING", classify("undo"))
        assertEquals("UNDO_CANCEL_MAPPING", classify("restore the recording"))
        assertEquals("UNDO_CANCEL_MAPPING", classify("bring it back"))
    }
}
