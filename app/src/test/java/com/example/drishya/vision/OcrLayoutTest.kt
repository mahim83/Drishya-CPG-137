package com.example.drishya.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading order, decided from coordinates.
 *
 * The old path used Cloud Vision's flat `fullTextAnnotation.text` and replaced newlines with
 * commas, discarding every bounding box. That is indistinguishable from correct on a single
 * centred sign and silently wrong on anything laid out in columns — a two-column room list
 * comes back interleaved line by line, so the app confidently reads out the wrong room
 * numbers. Nothing downstream can detect that, because by then the geometry is gone.
 */
class OcrLayoutTest {

    /** A word box, sized like real text so the height-relative tolerances behave. */
    private fun w(text: String, x: Int, y: Int, width: Int = text.length * 12, height: Int = 20) =
        OcrLayout.Word(text, x, y, x + width, y + height)

    @Test
    fun `a simple sign reads top to bottom`() {
        val words = listOf(
            w("WELCOME", 100, 10), w("TO", 200, 10), w("HOTEL", 240, 10),
            w("RECEPTION", 100, 60),
            w("GROUND", 100, 110), w("FLOOR", 190, 110)
        )
        assertEquals(
            listOf("WELCOME TO HOTEL", "RECEPTION", "GROUND FLOOR"),
            OcrLayout.readingOrder(words)
        )
    }

    @Test
    fun `words are ordered left to right regardless of the order they arrive in`() {
        // The API is under no obligation to return words in reading order, and does not.
        val words = listOf(
            w("FLOOR", 190, 110), w("WELCOME", 100, 10),
            w("GROUND", 100, 110), w("HOTEL", 240, 10), w("TO", 200, 10)
        )
        assertEquals(
            listOf("WELCOME TO HOTEL", "GROUND FLOOR"),
            OcrLayout.readingOrder(words)
        )
    }

    @Test
    fun `two columns are read one after the other, not interleaved`() {
        // The failure this exists to prevent: read line by line across the gutter, this
        // board says reception is room 202 — which is somebody else's room.
        val words = listOf(
            w("RECEPTION", 20, 100), w("201", 400, 100),
            w("ACCOUNTS", 20, 150), w("202", 400, 150),
            w("LIBRARY", 20, 200), w("203", 400, 200)
        )
        assertEquals(
            listOf("RECEPTION", "ACCOUNTS", "LIBRARY", "201", "202", "203"),
            OcrLayout.readingOrder(words)
        )
    }

    @Test
    fun `a heading spanning the page prevents a false column split`() {
        // "ROOMS -> 201" has a wide gap, but the title above crosses it, so it is a gap in
        // one line rather than a gutter through the page.
        val words = listOf(
            w("DEPARTMENT", 20, 20, width = 500),
            w("ROOMS", 20, 100), w("201", 400, 100),
            w("FLOORS", 20, 150), w("202", 400, 150)
        )
        val lines = OcrLayout.readingOrder(words)
        assertEquals(listOf("DEPARTMENT", "ROOMS 201", "FLOORS 202"), lines)
    }

    @Test
    fun `a stray corner label is not promoted to a column`() {
        // Two words in a corner are a footer, not a column; treating them as one would read
        // the whole page out of order to accommodate them.
        val words = listOf(
            w("PLATFORM", 20, 20), w("THREE", 130, 20),
            w("TRAINS", 20, 70), w("DELAYED", 110, 70),
            w("2026", 400, 300)
        )
        val lines = OcrLayout.readingOrder(words)
        assertEquals("PLATFORM THREE", lines.first())
        assertTrue(lines.contains("2026"))
    }

    @Test
    fun `a slightly tilted photo does not split every line in two`() {
        // Handheld shots are never square on. The band scales with the text's own height so
        // a few pixels of drift across a line stays one line.
        val words = listOf(
            w("EMERGENCY", 20, 100), w("EXIT", 140, 104), w("AHEAD", 200, 108)
        )
        assertEquals(listOf("EMERGENCY EXIT AHEAD"), OcrLayout.readingOrder(words))
    }

    @Test
    fun `lines close together stay distinct`() {
        val words = listOf(w("FIRST", 20, 100), w("SECOND", 20, 130))
        assertEquals(listOf("FIRST", "SECOND"), OcrLayout.readingOrder(words))
    }

    @Test
    fun `nothing legible produces nothing rather than noise`() {
        assertEquals(emptyList<String>(), OcrLayout.readingOrder(emptyList()))
        assertEquals(emptyList<String>(), OcrLayout.readingOrder(listOf(w("", 0, 0))))
    }

    @Test
    fun `the block form is what the speech shaper expects`() {
        val words = listOf(w("EXIT", 20, 20), w("LEFT", 20, 70))
        assertEquals("EXIT\nLEFT", OcrLayout.toBlock(words))
    }
}
