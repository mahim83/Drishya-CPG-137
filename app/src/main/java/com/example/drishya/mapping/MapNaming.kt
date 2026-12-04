package com.example.drishya.mapping

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Picks the name a new floor-plan map is saved, listed and announced under.
 *
 * The name is spoken ("New map installed: College Block C"), so it has to be something a
 * person would say. The old automatic name — "Entrance · 12 places · Dec 4, 01:14" — read
 * as a status line, not a name. In order of preference:
 *  1. the name the AI read off the plan (its printed title, or a short description);
 *  2. the photo's file name, when it is a real name and not a camera serial ("IMG_2031");
 *  3. "Floor plan, Dec 4".
 *
 * Pure Kotlin, JVM-tested (MapNamingTest).
 */
object MapNaming {

    /** Long enough for "Hospital OPD Wing, Ground Floor"; short enough to say in one breath. */
    const val MAX_LENGTH = 40

    fun choose(aiName: String?, fileName: String?, nowMs: Long, locale: Locale = Locale.US): String =
        clean(aiName)
            ?: fromFileName(fileName)
            ?: "Floor plan, " + SimpleDateFormat("MMM d", locale).format(Date(nowMs))

    /** Tidies a free-text name; null when nothing usable is left. */
    fun clean(raw: String?): String? {
        var s = raw?.replace(Regex("""\s+"""), " ")?.trim()?.trim('"', '\'', '.', ':', '-', '—')?.trim()
            ?: return null
        if (s.isEmpty()) return null
        // A plan title is often printed in capitals; spoken and listed, title case reads better.
        if (s.any { it.isLetter() } && s == s.uppercase() && s.any { it in 'A'..'Z' }) s = titleCase(s)
        if (s.length > MAX_LENGTH) {
            val cut = s.substring(0, MAX_LENGTH)
            s = cut.substringBeforeLast(' ', cut).trimEnd(',', '-', '—', ' ')
        }
        return s.ifEmpty { null }
    }

    /** "sample_map_3_college.png" → "Sample Map 3 College"; camera serials → null. */
    fun fromFileName(fileName: String?): String? {
        val stem = fileName?.substringBeforeLast('.')?.trim().orEmpty()
        if (stem.isEmpty() || CAMERA_NAME.containsMatchIn(stem)) return null
        val words = stem.replace(Regex("""[_\-.]+"""), " ").replace(Regex("""\s+"""), " ").trim()
        // Mostly digits (timestamps, hashes) is not a name.
        if (words.count { it.isLetter() } < 3) return null
        return clean(titleCase(words))
    }

    private fun titleCase(s: String): String =
        s.lowercase().split(' ').joinToString(" ") { w -> w.replaceFirstChar { it.uppercaseChar() } }

    private val CAMERA_NAME = Regex(
        """^(img|pxl|dsc|dscn|dcim|mvimg|photo|image|screenshot|scan|whatsapp image|signal|wp)[ _\-]?[\d_\- .]*""",
        RegexOption.IGNORE_CASE
    )
}
