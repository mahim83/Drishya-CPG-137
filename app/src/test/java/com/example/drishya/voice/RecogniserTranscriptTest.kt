package com.example.drishya.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verbatim transcripts captured from the device, kept because the failure they encode was
 * invisible from the code alone.
 *
 * The user said "save mapping … stop mapping … finish mapping" into a running recording and
 * nothing happened, over and over, until an occasional attempt worked. The classifier was
 * fine; the RECOGNISER was splitting "mapping" into two words — "my ping", "my pink" — so no
 * MAPPING token existed to match and the phrase fell through to the plain STOP pattern,
 * which stops navigation rather than the recording.
 *
 * Nothing about that is guessable from the vocabulary, so the real strings live here.
 */
class RecogniserTranscriptTest {

    @Test
    fun `mapping split across two words still finishes the recording`() {
        for (heard in listOf(
            "save my pink top Mein pink finish my ping",
            "save my pink stop my ping finish my ping",
            "save my pin stop my ping finish my ping",
            "save my ping", "finish my ping", "stop my ping"
        )) {
            assertEquals(heard, "FINISH_MAPPING", IntentClassifier.classify(heard))
        }
    }

    @Test
    fun `the word intact, or one letter short, also finishes`() {
        for (heard in listOf(
            "save mapping", "safe mapping", "finish mapping", "finish maping",
            "Kuchh Nahin Hua sev mapping"
        )) {
            assertEquals(heard, "FINISH_MAPPING", IntentClassifier.classify(heard))
        }
    }

    @Test
    fun `the room's own conversation is still ignored`() {
        // All captured from the passive microphone during the same session. The rejoining
        // above is deliberately loose, so these are what stop it from being reckless.
        for (heard in listOf(
            "good morning my name is I am Katrina BTech it proper University",
            "I am waiting I am very much interested in artificial intelligence",
            "bhai sala bhai Yahan Tak pahunche to mauka to Mile Ek plane karne ka resume mein",
            "main tere phone ko fod Dunga bhai ab",
            "record Karke Dikha Denge Ek Bar FIR record Karoge",
            // Near-misses invented to pin the edges: "making" is two edits from "mapping",
            // and "my ping" rejoins to within two — neither may act without a finish verb.
            "making tea in the kitchen now",
            "my ping is high today"
        )) {
            assertEquals(heard, "UNKNOWN", IntentClassifier.classify(heard))
        }
    }

    @Test
    fun `the neighbouring commands are unaffected`() {
        assertEquals("START_MAPPING", IntentClassifier.classify("start mapping"))
        assertEquals("START_MAPPING", IntentClassifier.classify("start recording"))
        assertEquals("MAPPING_STATUS", IntentClassifier.classify("am i mapping"))
        assertEquals("CANCEL_MAPPING", IntentClassifier.classify("discard mapping"))
        // Bare "stop" is still the global control, not a map command.
        assertEquals("STOP", IntentClassifier.classify("stop"))
        assertEquals("STOP", IntentClassifier.classify("stop navigation"))
    }
}
