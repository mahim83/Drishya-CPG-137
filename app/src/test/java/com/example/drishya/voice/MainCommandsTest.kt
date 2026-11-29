package com.example.drishya.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The handful of commands that carry the app day to day, exercised through the SAME path
 * the microphone uses — wake word required, resolved by the real classifier.
 *
 * These are pinned here because they are the ones a user actually reaches for. A refactor
 * that quietly breaks "take me to" is not a subtle regression; it is the app not working.
 */
class MainCommandsTest {

    private fun heard(phrase: String) =
        IntentClassifier.resolveToken(phrase, requireWakeWord = true)

    @Test
    fun `read text`() {
        for (p in listOf(
            "hey jarvis read text", "hey jarvis read this",
            "hey jarvis what does this say", "hey jarvis what's written here",
            "hey jarvis what is written",
            // "read it OUT" used to classify as EXIT — the exit pattern is a bare
            // (EXIT|OUT|LEAVE) and was tried first, so asking for a sign to be read
            // started walking the user to the door instead.
            "hey jarvis read it out", "hey jarvis read the exit sign"
        )) {
            assertEquals(p, "READ_TEXT", heard(p))
        }
    }

    @Test
    fun `the exit words still route when nothing is being read`() {
        for (p in listOf("hey jarvis take me out", "hey jarvis where is the exit")) {
            assertEquals(p, "EXIT", heard(p))
        }
    }

    @Test
    fun `where am i`() {
        for (p in listOf(
            "hey jarvis where am i", "hey jarvis where am I right now"
        )) {
            assertEquals(p, "WHERE_AM_I", heard(p))
        }
    }

    @Test
    fun `start mapping and start recording are the same command`() {
        for (p in listOf(
            "hey jarvis start mapping", "hey jarvis start recording",
            "hey jarvis begin mapping", "hey jarvis start the map",
            "hey jarvis record this place"
        )) {
            assertEquals(p, "START_MAPPING", heard(p))
        }
    }

    @Test
    fun `take me to a place`() {
        // Anything not on the indoor map becomes a place query the outdoor search resolves.
        for (p in listOf(
            "hey jarvis take me to Apollo Pharmacy",
            "hey jarvis navigate to Connaught Place",
            "hey jarvis go to the library"
        )) {
            assertTrue(
                "$p -> ${heard(p)}",
                heard(p).startsWith(IntentClassifier.PLACE_QUERY_PREFIX) ||
                    IntentClassifier.isDestination(heard(p))
            )
        }
    }

    @Test
    fun `take me to preserves the place name for the search`() {
        val token = heard("hey jarvis take me to Apollo Pharmacy")
        assertTrue(
            "casing must survive for Places to match: $token",
            token.contains("Apollo Pharmacy")
        )
    }
}
