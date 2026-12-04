package com.example.drishya.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the shaping that turns OCR layout into speech. The cases here are the ones that
 * actually reached the user's ears as garbage: spaced-out signage read letter by letter,
 * and wrapped sentences chopped into comma-separated fragments.
 */
class SpokenTextTest {

    @Test
    fun `letters spaced across lines become one word`() {
        // A sign reading "EXIT" with each letter on its own row — the exact input that
        // made the app spell text out one character at a time.
        assertEquals("EXIT.", SpokenText.forSpeech("E\nX\nI\nT"))
    }

    @Test
    fun `letters spaced across one line become one word`() {
        assertEquals("EXIT NOW.", SpokenText.forSpeech("E X I T  N O W"))
    }

    @Test
    fun `a wrapped sentence is joined, not chopped into fragments`() {
        val raw = "Please use the side\nentrance during\nconstruction"
        assertEquals("Please use the side entrance during construction.", SpokenText.forSpeech(raw))
    }

    @Test
    fun `separate notices become separate sentences`() {
        val raw = "Reception\nSecond floor\nOpen 9 to 5"
        assertEquals("Reception. Second floor. Open 9 to 5.", SpokenText.forSpeech(raw))
    }

    @Test
    fun `existing punctuation is respected rather than doubled`() {
        // The hazard prefix leads, because a warning word can sit anywhere in the text and
        // the user cannot see which kind of sign they are pointing at.
        assertEquals("Warning. Danger. Keep out.", SpokenText.forSpeech("Danger.\nKeep out."))
    }

    @Test
    fun `short real words are not mistaken for spaced letters`() {
        // Two lone tokens is normal labelling, not a spaced-out word.
        assertEquals("A 4.", SpokenText.forSpeech("A 4"))
    }

    @Test
    fun `decorative rules and bullets are dropped`() {
        val raw = "MENU\n--------\n* Tea\n* Coffee"
        assertEquals("MENU. Tea. Coffee.", SpokenText.forSpeech(raw))
    }

    @Test
    fun `a repeated line is only spoken once`() {
        assertEquals("Exit.", SpokenText.forSpeech("Exit\nExit\nExit"))
    }

    @Test
    fun `blank and whitespace-only input yields nothing to speak`() {
        assertEquals("", SpokenText.forSpeech(""))
        assertEquals("", SpokenText.forSpeech("   \n\n  \n"))
        assertEquals("", SpokenText.forSpeech("---\n***\n|||"))
    }

    @Test
    fun `a wall of text stops at a sentence and says there is more`() {
        val raw = (1..60).joinToString("\n") { "Notice number $it." }
        val spoken = SpokenText.forSpeech(raw)
        assertTrue("should be capped, was ${spoken.length}", spoken.length < 500)
        assertTrue(spoken.contains("more text"))
        // Cut cleanly, not mid-word.
        assertFalse(spoken.substringBefore(" There's more").endsWith("Notice number"))
    }

    @Test
    fun `short text is left alone`() {
        assertEquals("Platform 3.", SpokenText.forSpeech("Platform 3"))
    }

    @Test
    fun `collapsed whitespace never leaves gaps before punctuation`() {
        assertEquals("Closed today.", SpokenText.forSpeech("Closed    today ."))
    }

    // ── Script detection, for picking the right voice ──

    // ── Signage that means something a speech engine would otherwise drop ──

    @Test
    fun `an arrow becomes a direction the listener can act on`() {
        // An arrow is the most useful thing on a wayfinding sign and the least useful thing
        // to a TTS engine, which skips it silently.
        assertEquals("EXIT, to your right.", SpokenText.forSpeech("EXIT →"))
        assertEquals("EXIT, to your left.", SpokenText.forSpeech("← EXIT"))
        assertEquals("Reception, straight ahead.", SpokenText.forSpeech("Reception ↑"))
    }

    @Test
    fun `typed arrows are handled as well as the glyphs`() {
        assertEquals("Lift, to your right.", SpokenText.forSpeech("Lift ->"))
        assertEquals("Stairs, to your left.", SpokenText.forSpeech("Stairs <-"))
    }

    @Test
    fun `a hazard is announced before the sign is read`() {
        assertEquals(
            "Warning. DANGER HIGH VOLTAGE.",
            SpokenText.forSpeech("DANGER HIGH VOLTAGE")
        )
    }

    @Test
    fun `an ordinary notice is not dressed up as a hazard`() {
        // A prefix that fires on everything stops carrying information. An emergency exit
        // is the way OUT of danger, and "Warning" in front of it says the opposite.
        assertEquals(
            "Please use the side entrance during construction.",
            SpokenText.forSpeech("Please use the side\nentrance during construction.")
        )
        assertEquals("EMERGENCY EXIT.", SpokenText.forSpeech("EMERGENCY EXIT"))
    }

    @Test
    fun `a room range reads as a range`() {
        assertEquals("ROOMS 201 to 210.", SpokenText.forSpeech("ROOMS 201-210"))
    }

    @Test
    fun `devanagari is detected so a Hindi voice can be chosen`() {
        assertTrue(SpokenText.containsDevanagari("प्रवेश द्वार"))
        assertTrue(SpokenText.containsDevanagari("Exit / निकास"))
    }

    @Test
    fun `plain english is not flagged as devanagari`() {
        assertFalse(SpokenText.containsDevanagari("Emergency Exit"))
        assertFalse(SpokenText.containsDevanagari(""))
    }

    // ── Which voice reads mixed-script text ──

    @Test
    fun `an English label with a few Hindi words is read by the English voice`() {
        // Field log: "Amul. GOLD. MILKY MILK अमल. PASTEURISED FULL CREAM" switched the WHOLE
        // sentence to the Hindi voice, which wasn't installed — and nothing was heard.
        val text = "Amul. GOLD. MILKY MILK अमल. PASTEURISED FULL CREAM MILK"
        assertFalse(SpokenText.mostlyDevanagari(text))
        assertEquals("Amul. GOLD. MILKY MILK. PASTEURISED FULL CREAM MILK", SpokenText.withoutDevanagari(text))
    }

    @Test
    fun `text that is mostly Hindi is for the Hindi voice`() {
        assertTrue(SpokenText.mostlyDevanagari("आपातकालीन निकास EXIT"))
    }

    @Test
    fun `removing Hindi from Hindi-only text leaves nothing to say`() {
        assertEquals("", SpokenText.withoutDevanagari("आपातकालीन निकास"))
    }

    // ── Junk fragments (field log, Dec 2026: "read this" pointed at a screen) ──

    @Test
    fun `screen OCR junk is dropped, real words are kept`() {
        val spoken = SpokenText.forSpeech("google.com CONORN1062106rf - AKLOODLETgDyOg\nPlatform 2 trains to Delhi")
        assertEquals("Platform 2 trains to Delhi.", spoken)
    }

    @Test
    fun `a line that is mostly fragments is dropped whole`() {
        assertNull(SpokenText.dropJunk("To ( m ) f ance Each"))
        assertNull(SpokenText.dropJunk("1C1ONG dac0732 x9Qz Se C pics"))
    }

    @Test
    fun `nothing but junk reads as no clear text`() {
        assertEquals("", SpokenText.forSpeech("CONORN1062106rf AKLOODLETgDyOg\n( m ) f"))
    }

    @Test
    fun `sign-style numbers, codes and quantities survive`() {
        for (token in listOf("101", "101A", "B12", "A-101", "2nd", "500ml", "5kg", "24x7", "10am",
                             "12/05/2026", "10:30", "COVID-19", "ATM", "OPD", "iPhone", "McDonald", "a", "I")) {
            assertEquals(token, token, SpokenText.dropJunk(token))
        }
    }

    @Test
    fun `ordinary signs are untouched`() {
        assertEquals("Room 101, Physics Lab.", SpokenText.forSpeech("Room 101, Physics Lab"))
        assertEquals("Amul Gold Full Cream Milk 500ml.", SpokenText.forSpeech("Amul Gold Full Cream Milk 500ml"))
    }

    @Test
    fun `Hindi is never treated as junk`() {
        assertEquals("निकास", SpokenText.dropJunk("निकास"))
    }
}
