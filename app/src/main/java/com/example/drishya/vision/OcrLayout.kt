package com.example.drishya.vision

import kotlin.math.abs
import kotlin.math.max

/**
 * Reconstructs the READING ORDER of text from where it physically sits on the page.
 *
 * The previous OCR path asked Cloud Vision for the whole page and used `fullTextAnnotation.
 * text`, a flat string, then replaced every newline with a comma. Every bounding box the API
 * returned was discarded. That is fine for a single centred sign and wrong for anything else:
 * a two-column notice comes back with the columns interleaved line by line, so a room list
 * reads "Reception 201, Accounts 202" when the board actually says reception is room 201.
 *
 * Nothing downstream can repair that, because by then the geometry is gone. So the ordering
 * decision is made here, from coordinates, before any text is joined:
 *
 *  1. COLUMNS FIRST. A vertical gutter with no text crossing it anywhere on the page splits
 *     the layout; each column is read fully, top to bottom, before the next is started.
 *  2. THEN LINES. Words whose vertical centres share a band are one line, ordered left to
 *     right — rather than trusting the order the API happened to return them in.
 *
 * Pure Kotlin and coordinate-only, so the whole ordering rule is testable without a camera,
 * a network or an API key.
 */
object OcrLayout {

    /** One recognised word and the box it occupies, in image pixels. */
    data class Word(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val centreX: Float get() = (left + right) / 2f
        val centreY: Float get() = (top + bottom) / 2f
        val height: Int get() = (bottom - top).coerceAtLeast(1)
        val width: Int get() = (right - left).coerceAtLeast(1)
    }

    /**
     * Returns the page's lines in the order a sighted reader would take them.
     * Empty when there is nothing legible.
     */
    fun readingOrder(words: List<Word>): List<String> {
        val usable = words.filter { it.text.isNotBlank() }
        if (usable.isEmpty()) return emptyList()

        return splitIntoColumns(usable).flatMap { column -> linesWithin(column) }
    }

    /** Convenience: reading order as a newline-joined block, ready for [SpokenText]. */
    fun toBlock(words: List<Word>): String = readingOrder(words).joinToString("\n")

    // ── Columns ─────────────────────────────────────────────────────────────────────

    /**
     * Splits into columns at vertical gutters. Returns the columns left to right, or the
     * whole page as one column when there is no clean split.
     *
     * A gutter must be free of text over the ENTIRE page height, not merely between two
     * lines. That is what stops a sign like "ROOMS → 201-210" being torn into two columns:
     * the heading above it crosses the gap, so the gap is not a gutter.
     */
    private fun splitIntoColumns(words: List<Word>): List<List<Word>> {
        if (words.size < MIN_WORDS_PER_COLUMN * 2) return listOf(words)

        val pageLeft = words.minOf { it.left }
        val pageRight = words.maxOf { it.right }
        val pageWidth = (pageRight - pageLeft).coerceAtLeast(1)
        val minGutter = (pageWidth * MIN_GUTTER_FRACTION).toInt().coerceAtLeast(1)

        // Sweep left to right over the x-intervals the words occupy, looking for a run of
        // x with nothing in it at all.
        val intervals = words.map { it.left to it.right }.sortedBy { it.first }
        var reach = intervals.first().second
        var bestGapStart = -1
        var bestGapWidth = 0

        for ((left, right) in intervals.drop(1)) {
            if (left - reach > bestGapWidth) {
                bestGapWidth = left - reach
                bestGapStart = reach
            }
            reach = max(reach, right)
        }

        if (bestGapWidth < minGutter || bestGapStart < 0) return listOf(words)

        val boundary = bestGapStart + bestGapWidth / 2f
        val leftColumn = words.filter { it.centreX < boundary }
        val rightColumn = words.filter { it.centreX >= boundary }

        // Both sides must be substantial, and must actually sit SIDE BY SIDE — sharing a
        // vertical span. Without that check a footer offset to one corner would be promoted
        // to a column and read out of order.
        if (leftColumn.size < MIN_WORDS_PER_COLUMN || rightColumn.size < MIN_WORDS_PER_COLUMN) {
            return listOf(words)
        }
        if (!verticallyOverlapping(leftColumn, rightColumn)) return listOf(words)

        return listOf(leftColumn, rightColumn)
    }

    /** True when the two groups occupy enough of the same vertical range to be columns. */
    private fun verticallyOverlapping(a: List<Word>, b: List<Word>): Boolean {
        val aTop = a.minOf { it.top }
        val aBottom = a.maxOf { it.bottom }
        val bTop = b.minOf { it.top }
        val bBottom = b.maxOf { it.bottom }
        val overlap = minOf(aBottom, bBottom) - maxOf(aTop, bTop)
        val shorter = minOf(aBottom - aTop, bBottom - bTop).coerceAtLeast(1)
        return overlap.toFloat() / shorter >= MIN_COLUMN_OVERLAP
    }

    // ── Lines ───────────────────────────────────────────────────────────────────────

    /**
     * Groups one column's words into lines by vertical band, each ordered left to right.
     *
     * The band is scaled by the text's own height rather than a fixed pixel tolerance,
     * because the same sign photographed from two metres and from ten centimetres produces
     * wildly different absolute coordinates for identical layout.
     */
    private fun linesWithin(words: List<Word>): List<String> {
        if (words.isEmpty()) return emptyList()

        val typicalHeight = medianHeight(words)
        val sorted = words.sortedWith(compareBy({ it.top }, { it.left }))

        val lines = ArrayList<MutableList<Word>>()
        var currentCentre = sorted.first().centreY
        var current = mutableListOf<Word>()

        for (word in sorted) {
            val tolerance = max(typicalHeight, word.height.toFloat()) * LINE_BAND_FRACTION
            if (current.isEmpty() || abs(word.centreY - currentCentre) <= tolerance) {
                current.add(word)
                // Track the running centre so a line that drifts (perspective, a tilted
                // photo) stays one line instead of splitting halfway across.
                currentCentre = current.sumOf { it.centreY.toDouble() }.toFloat() / current.size
            } else {
                lines.add(current)
                current = mutableListOf(word)
                currentCentre = word.centreY
            }
        }
        if (current.isNotEmpty()) lines.add(current)

        return lines.map { line ->
            line.sortedBy { it.left }.joinToString(" ") { it.text }.trim()
        }.filter { it.isNotBlank() }
    }

    private fun medianHeight(words: List<Word>): Float {
        val heights = words.map { it.height }.sorted()
        return heights[heights.size / 2].toFloat()
    }

    // ── Tuning ──────────────────────────────────────────────────────────────────────

    /** A gutter narrower than this share of the page is ordinary word spacing. */
    private const val MIN_GUTTER_FRACTION = 0.08f

    /** Below this a "column" is a stray label, not a column. */
    private const val MIN_WORDS_PER_COLUMN = 3

    /** How much of their height two columns must share to count as side by side. */
    private const val MIN_COLUMN_OVERLAP = 0.5f

    /**
     * Half a line's height either side of its centre. Tighter and a slightly tilted photo
     * splits every line in two; looser and a heading merges into the line beneath it.
     */
    private const val LINE_BAND_FRACTION = 0.55f
}
