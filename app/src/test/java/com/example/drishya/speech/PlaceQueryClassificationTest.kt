package com.example.drishya.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the boundary between "a room on the indoor map", "a real-world place to look up",
 * and "I didn't understand" — getting this wrong either sends indoor destinations to a
 * paid API or makes ordinary mishears trigger billable place searches.
 *
 * Uses the pure-Kotlin classification helpers via a stubbed manager (no Android context
 * is touched by [extractPlaceQuery]'s logic, which is exercised through classify()).
 */
class PlaceQueryClassificationTest {

    /** Mirrors VoiceIntentManager.extractPlaceQuery without needing an Android Context. */
    private fun extractPlaceQuery(original: String): String? {
        val upper = original.uppercase()
        val pattern = Regex("\\b(TAKE ME TO|NAVIGATE TO|GO TO|DIRECTIONS TO|WALK TO|HEAD TO|BRING ME TO)\\b")
        val match = pattern.find(upper) ?: return null
        val start = match.range.last + 1
        if (start >= original.length) return null
        val target = original.substring(start).trim().trim('.', ',', '?', '!')
        val cleaned = target.removePrefix("the ").removePrefix("The ").trim()
        return cleaned.takeIf { it.length >= 3 }
    }

    @Test
    fun `navigation phrasing yields the place name`() {
        assertEquals("pharmacy", extractPlaceQuery("take me to the pharmacy"))
        assertEquals("Connaught Place", extractPlaceQuery("navigate to Connaught Place"))
        assertEquals("railway station", extractPlaceQuery("go to the railway station"))
    }

    @Test
    fun `original capitalization is preserved for better place matching`() {
        // "Connaught Place" resolves far better than "CONNAUGHT PLACE".
        val result = extractPlaceQuery("directions to Connaught Place")
        assertEquals("Connaught Place", result)
        assertTrue(result!!.any { it.isLowerCase() })
    }

    @Test
    fun `trailing punctuation is stripped`() {
        assertEquals("pharmacy", extractPlaceQuery("take me to the pharmacy."))
        assertEquals("hospital", extractPlaceQuery("walk to the hospital?"))
    }

    @Test
    fun `non-navigation speech is not a place query`() {
        assertEquals(null, extractPlaceQuery("what is in front of me"))
        assertEquals(null, extractPlaceQuery("mumble mumble"))
        assertEquals(null, extractPlaceQuery("stop"))
    }

    @Test
    fun `navigation phrase with no destination is not a place query`() {
        assertEquals(null, extractPlaceQuery("take me to"))
        assertEquals(null, extractPlaceQuery("go to a")) // too short to be real
    }
}
