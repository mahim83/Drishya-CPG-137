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
            // Arrows first: they are meaning, not decoration, and stripDecoration would
            // otherwise be entitled to treat them as noise.
            .map { expandArrows(it) }
            .map { expandNumberRanges(it) }
            .map { stripDecoration(it) }
            .filter { it.isNotBlank() }

        if (lines.isEmpty()) return ""

        // A sign whose letters land on separate LINES ("E", "X", "I", "T") is the same
        // problem one level up, so lone-character lines are merged before anything else.
        val merged = mergeSingleCharLines(lines)
            .map { mergeSpacedCharacters(it) }
            .let { dropConsecutiveDuplicates(it) }
            // After the merges, so "E X I T" is already the word EXIT, not three stray letters.
            .mapNotNull { dropJunk(it) }

        // Nothing that reads as language survived: say "no clear text" rather than speak
        // punctuation. (One real word is enough — "EXIT" is a whole sign.)
        if (merged.isEmpty()) return ""

        val joined = joinIntoSentences(merged)
        return prependWarning(truncateAtSentence(tidy(joined), maxChars))
    }

    /**
     * Turns arrow glyphs into the direction they mean.
     *
     * An arrow is the most useful thing on a wayfinding sign and the least useful thing to a
     * speech engine, which either skips it silently or names the character. The phrase is
     * appended rather than substituted in place so it reads naturally whichever side of the
     * text the arrow sits on: both "EXIT →" and "→ EXIT" become "EXIT, to your right".
     */
    private fun expandArrows(line: String): String {
        var stripped = line
        val directions = LinkedHashSet<String>()

        // Multi-character forms first, or the '-' and '<' of "<-" survive as debris.
        for ((pattern, phrase) in ASCII_ARROWS) {
            if (stripped.contains(pattern)) {
                directions.add(phrase)
                stripped = stripped.replace(pattern, " ")
            }
        }
        val remaining = StringBuilder()
        for (ch in stripped) {
            val phrase = ARROW_GLYPHS[ch]
            if (phrase != null) directions.add(phrase) else remaining.append(ch)
        }

        // No arrow: hand the line back UNTOUCHED. Collapsing whitespace here would destroy
        // the wide gaps that separate words on a spaced-out sign, and "E X I T  N O W"
        // would come out as "EXITNOW".
        if (directions.isEmpty()) return line

        val body = remaining.toString().trim()
        if (body.isEmpty()) {
            return directions.joinToString(" and ").replaceFirstChar { it.uppercase() }
        }
        return "$body, ${directions.joinToString(" and ")}"
    }

    /** "201-210" → "201 to 210". A dash between numbers is a range, and reads as one. */
    private fun expandNumberRanges(line: String): String =
        line.replace(Regex("(\\d)\\s*[-–—]\\s*(\\d)"), "$1 to $2")

    /**
     * Leads with the hazard when the text contains one.
     *
     * Someone pointing a camera at a sign has no way to know it is a warning until the words
     * arrive, and the hazard word can sit anywhere in the text — including after a line of
     * boilerplate. Leading with "Warning" costs one word and moves the part that matters to
     * where it cannot be missed.
     */
    private fun prependWarning(text: String): String {
        if (text.isBlank()) return text
        val upper = text.uppercase()
        if (upper.startsWith("WARNING")) return text
        return if (HAZARD_WORDS.any { upper.contains(it) }) "Warning. $text" else text
    }

    /** True when the text contains Devanagari, so the caller can pick a Hindi voice. */
    fun containsDevanagari(text: String): Boolean =
        text.any { it.code in 0x0900..0x097F }

    /**
     * Whether the Hindi voice should read [text]: at least as much Devanagari as Latin.
     *
     * Switching on ANY Devanagari was the field bug: an English milk label with one Hindi
     * word went to a Hindi voice that wasn't installed, failed twice, and nothing was heard.
     */
    fun mostlyDevanagari(text: String): Boolean {
        val dev = text.count { it.code in 0x0900..0x097F && it.isLetter() }
        val latin = text.count { it in 'A'..'Z' || it in 'a'..'z' }
        return dev > 0 && dev >= latin
    }

    /** [text] with its Devanagari removed, for the English voice. "" if nothing is left. */
    fun withoutDevanagari(text: String): String {
        val cleaned = text
            .replace(Regex("""[ऀ-ॿ]+"""), " ")
            .replace(Regex("""\s+([.,!?;:])"""), "$1")
            .replace(Regex("""([.,!?;:])[.,!?;:\s]*(?=[.,!?;:])"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trimStart('.', ',', '!', '?', ';', ':', ' ')
        return if (cleaned.any { it.isLetterOrDigit() }) cleaned else ""
    }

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

    /**
     * Removes OCR fragments that cannot be words, and drops a line that is mostly fragments.
     *
     * Pointed at a screen or a cluttered label, OCR returns everything it can see as text:
     * "google.com CONORN1062106rf - AKLOODLETgDyOg" and "To ( m ) f ance Each" (field log,
     * Dec 2026, 171 and 304 words), recited until the length cap. Real misreads of real words
     * ("chaned", "whited") can't be told apart from words without a dictionary and are left
     * alone; what goes is what no language looks like — letters and digits mixed outside the
     * shapes signs actually use, capitals scattered through a word, lone stray letters and
     * brackets. Devanagari is never touched.
     *
     * Returns null when under half of the line's tokens survive: a line that is mostly noise
     * is noise, and its two surviving "words" would only mislead.
     */
    internal fun dropJunk(line: String): String? {
        val tokens = line.split(' ').filter { it.isNotBlank() }
        if (tokens.isEmpty()) return null
        val kept = tokens.filter { looksLikeWord(it) }
        if (kept.isEmpty() || kept.size * 2 < tokens.size) return null
        return kept.joinToString(" ")
    }

    private fun looksLikeWord(token: String): Boolean {
        if (containsDevanagari(token)) return true
        // Judge the token without the punctuation that clings to it ("Exit," "(B12)").
        val core = token.trim { !it.isLetterOrDigit() }
        if (core.isEmpty()) return false

        val letters = core.count { it.isLetter() }
        val digits = core.count { it.isDigit() }
        if (letters == 0) return digits in 1..8 || DATE_OR_TIME.matches(core) // 101, 2026, 12/05/2026
        if (digits > 0) return SIGN_ALPHANUMERIC.matches(core)               // B12, 101A, 500ml, 2nd

        if (core.length == 1) return core in LONE_LETTER_WORDS
        if (core.length > MAX_WORD_LENGTH && !core.contains('.')) return false
        // Capitals scattered through a word ("AKLOODLETgDyOg", "tgDyOg") — but not "iPhone"
        // or "McDonald": one capital after a lower-case start is allowed.
        val innerUpperAfterLower = core.windowed(2).count { it[0].isLowerCase() && it[1].isUpperCase() }
        if (innerUpperAfterLower > 1) return false
        // Four or more letters with no vowel is not English ("Grrph"); short acronyms are fine.
        if (core.none { it.lowercaseChar() in VOWELS } && core.length >= 4 && core != core.uppercase()) return false
        return true
    }

    /** "B12", "A101", "101A", "2nd", "500ml", "5kg", "24x7", "10am", "4G", "COVID-19". */
    private val SIGN_ALPHANUMERIC = Regex(
        """(?i)^(?:[a-z]{1,2}-?\d{1,4}[a-z]?|\d{1,5}[a-z]{1,3}|\d+(?:st|nd|rd|th)|\d+x\d+|[a-z]+-\d{1,3}|\d+[a-z]?/\d+[a-z]?)$"""
    )
    private val DATE_OR_TIME = Regex("""^\d{1,4}[/.:\-]\d{1,2}(?:[/.:\-]\d{1,4})?$""")
    private val LONE_LETTER_WORDS = setOf("a", "A", "I", "&")
    private const val VOWELS = "aeiouy"
    private const val MAX_WORD_LENGTH = 20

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

    /**
     * Directions spoken from the reader's point of view, not the sign's. "To your right" is
     * actionable; "right arrow" is a description of a picture.
     */
    private val ARROW_GLYPHS = mapOf(
        '→' to "to your right", '⟶' to "to your right", '➔' to "to your right",
        '➜' to "to your right", '►' to "to your right", '▶' to "to your right",
        '⇒' to "to your right", '↦' to "to your right",
        '←' to "to your left", '⟵' to "to your left", '◄' to "to your left",
        '◀' to "to your left", '⇐' to "to your left",
        '↑' to "straight ahead", '⇑' to "straight ahead", '▲' to "straight ahead",
        '↓' to "down", '⇓' to "down", '▼' to "down",
        '↗' to "ahead and to your right", '↘' to "down and to your right",
        '↖' to "ahead and to your left", '↙' to "down and to your left"
    )

    /** Typed equivalents, which appear on printed notices more often than the glyphs. */
    private val ASCII_ARROWS = listOf(
        "-->" to "to your right", "->" to "to your right", "=>" to "to your right",
        "<--" to "to your left", "<-" to "to your left", "<=" to "to your left"
    )

    /**
     * Words whose presence makes the whole reading a warning.
     *
     * Kept to things that are actually dangerous. "CONSTRUCTION" was in this list and turned
     * an ordinary notice — "Please use the side entrance during construction" — into a
     * warning, which is how a hazard prefix stops meaning anything. Likewise "EMERGENCY
     * EXIT" and "FIRE EXIT" name the way OUT of danger; prefixing them with "Warning" tells
     * the user the opposite of what the sign does.
     */
    private val HAZARD_WORDS = listOf(
        "DANGER", "CAUTION", "HAZARD", "HIGH VOLTAGE", "FLAMMABLE", "TOXIC",
        "KEEP OUT", "NO ENTRY", "DO NOT ENTER", "WET FLOOR",
        "BIOHAZARD", "EXPLOSIVE", "DEEP EXCAVATION", "CORROSIVE"
    )

    /** About twenty seconds of speech; past that nobody is still listening. */
    private const val MAX_SPOKEN_CHARS = 400
}
