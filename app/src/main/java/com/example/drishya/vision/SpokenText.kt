package com.example.drishya.vision

/**
 * Turns raw OCR output into something a speech engine reads as SENTENCES.
 *
 * OCR does not return prose. It returns a layout: one line per visual row, in reading
 * order, with no idea which rows are one sentence wrapped and which are separate notices.
 * Fed to a TTS engine unchanged, that produces the field complaint this exists to fix —
 * text read out a character at a time.
 *
 * Two things cause it, and both are handled here:
 *
 *  1. WIDELY-SPACED SIGNAGE. A sign that reads "E X I T" on the wall comes back with each
 *     letter as its own token, and every engine spells that out letter by letter. Runs of
 *     lone characters are therefore rejoined into words.
 *  2. LINE BREAKS PUNCTUATED AS PAUSES. Replacing every newline with a comma — which is
 *     what this app did — makes a five-line notice read as a stammering list. Whether a
 *     break is a wrapped sentence or a new one is decided from how the next line starts.
 *
 * Pure Kotlin, so the whole shaping rule is testable without a camera.
 */
object SpokenText {

    /**
     * Shapes [raw] for speech. Returns an empty string when nothing usable is left, so
     * callers can fall back to "no text detected" rather than speaking punctuation.
     */
    fun forSpeech(raw: String, maxChars: Int = MAX_SPOKEN_CHARS): String {
        if (raw.isBlank()) return ""

        val lines = raw
            .replace(' ', ' ')
            .split('\n')
            .map { stripDecoration(it) }
            .filter { it.isNotBlank() }

        if (lines.isEmpty()) return ""

        // A sign whose letters land on separate LINES ("E", "X", "I", "T") is the same
        // problem one level up, so lone-character lines are merged before anything else.
        val merged = mergeSingleCharLines(lines)
            .map { mergeSpacedCharacters(it) }
            .let { dropConsecutiveDuplicates(it) }

        val joined = joinIntoSentences(merged)
        return truncateAtSentence(tidy(joined), maxChars)
    }

    /** True when the text contains Devanagari, so the caller can pick a Hindi voice. */
    fun containsDevanagari(text: String): Boolean =
        text.any { it.code in 0x0900..0x097F }

    /** Removes rules, bullets and box-drawing that carry nothing when spoken. */
    private fun stripDecoration(line: String): String {
        val cleaned = line
            .replace(Regex("[|_=~•·●▪■□◆★☆*]+"), " ")
            .replace(Regex("[-–—]{2,}"), " ")
            .trim()
        // A line that was ONLY decoration is now punctuation and whitespace; drop it.
        return if (cleaned.none { it.isLetterOrDigit() }) "" else cleaned
    }

    /**
     * Joins runs of at least [MIN_RUN] lone-character lines into a single word.
     * Two is deliberately not enough — "A" then "4" is plausibly a real label.
     */
    private fun mergeSingleCharLines(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            if (lines[i].length == 1 && lines[i][0].isLetterOrDigit()) {
                var j = i
                val word = StringBuilder()
                while (j < lines.size && lines[j].length == 1 && lines[j][0].isLetterOrDigit()) {
                    word.append(lines[j])
                    j++
                }
                if (word.length >= MIN_RUN) {
                    out.add(word.toString())
                    i = j
                    continue
                }
            }
            out.add(lines[i])
            i++
        }
        return out
    }

    /**
     * "E X I T  N O W" → "EXIT NOW". Same rule, applied within a single line.
     *
     * The WIDER gap is what separates the words. Splitting on any whitespace first would
     * lose that and glue every letter on the line into one run — the sign would come out
     * as "EXITNOW".
     */
    private fun mergeSpacedCharacters(line: String): String =
        line.split(Regex(" {2,}|\t+"))
            .filter { it.isNotBlank() }
            .joinToString(" ") { mergeRunsIn(it) }

    private fun mergeRunsIn(group: String): String {
        val tokens = group.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val out = ArrayList<String>(tokens.size)
        var i = 0
        while (i < tokens.size) {
            if (tokens[i].length == 1 && tokens[i][0].isLetterOrDigit()) {
                var j = i
                val word = StringBuilder()
                while (j < tokens.size && tokens[j].length == 1 && tokens[j][0].isLetterOrDigit()) {
                    word.append(tokens[j])
                    j++
                }
                if (word.length >= MIN_RUN) {
                    out.add(word.toString())
                    i = j
                    continue
                }
            }
            out.add(tokens[i])
            i++
        }
        return out.joinToString(" ")
    }

    /** OCR frequently repeats a line it saw twice; hearing it twice is just confusing. */
    private fun dropConsecutiveDuplicates(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        for (line in lines) {
            if (out.lastOrNull()?.equals(line, ignoreCase = true) != true) out.add(line)
        }
        return out
    }

    /**
     * Decides, per line break, whether it continues a sentence or starts a new one.
     *
     * A line already ending in punctuation, or one whose successor starts with a capital
     * or a digit, is a boundary. A successor starting lower-case is a wrapped sentence and
     * is joined with a plain space — which is the difference between "Please use, the side,
     * entrance" and "Please use the side entrance."
     */
    private fun joinIntoSentences(lines: List<String>): String {
        val sb = StringBuilder()
        for ((index, line) in lines.withIndex()) {
            sb.append(line)
            if (index == lines.lastIndex) break

            val endsSentence = line.lastOrNull()?.let { it in ".!?:;" } == true
            val nextStartsNew = lines[index + 1].firstOrNull()
                ?.let { it.isUpperCase() || it.isDigit() } == true

            sb.append(if (endsSentence) " " else if (nextStartsNew) ". " else " ")
        }
        return sb.toString()
    }

    private fun tidy(text: String): String = text
        .replace(Regex("\\s+"), " ")
        .replace(Regex("\\s+([,.!?;:])"), "$1")
        .replace(Regex("([,.!?;:]){2,}"), "$1")
        .trim()
        .let { if (it.isNotEmpty() && it.last() !in ".!?") "$it." else it }

    /**
     * Caps the length at a sentence boundary. A wall of text read start to finish is
     * unusable — by the fourth sentence the user has stopped listening and still has no
     * way to skip — so it stops cleanly and says there is more.
     */
    private fun truncateAtSentence(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val cut = text.take(maxChars)
        val lastStop = cut.lastIndexOfAny(charArrayOf('.', '!', '?'))
        val body = if (lastStop > maxChars / 3) cut.take(lastStop + 1) else "${cut.trimEnd()}…"
        return "$body There's more text than I can read out."
    }

    /** Consecutive lone characters needed before they're treated as one word. */
    private const val MIN_RUN = 3

    /** About twenty seconds of speech; past that nobody is still listening. */
    private const val MAX_SPOKEN_CHARS = 400
}
