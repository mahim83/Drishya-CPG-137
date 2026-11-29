package com.example.drishya.vision

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The pure half of scene description: sizing the photo for upload, shaping the AI's text
 * for speech, and what to say when a description can't be had. JVM-tested (SceneReplyTest).
 */
object SceneReply {

    /**
     * Longest side of the uploaded frame. The server asks the model for "low detail"
     * vision, which works from a 512 px image anyway — so 768 px loses nothing the model
     * would use, and uploads in a fraction of the time on a street-corner connection.
     */
    const val UPLOAD_MAX_PX = 768

    /** About 30 seconds of speech. A scene description longer than that stops being heard. */
    const val MAX_SPOKEN_CHARS = 450

    enum class Reason { OFFLINE, NOT_SIGNED_IN, NO_CAMERA, QUOTA, FAILED }

    /**
     * Maps a Firebase Functions error code name (null for a non-Firebase failure, i.e. no
     * network at all) to what the user is told.
     */
    fun reasonFor(codeName: String?): Reason = when (codeName) {
        null, "UNAVAILABLE", "DEADLINE_EXCEEDED", "CANCELLED", "UNKNOWN" -> Reason.OFFLINE
        "RESOURCE_EXHAUSTED" -> Reason.QUOTA
        "UNAUTHENTICATED", "PERMISSION_DENIED" -> Reason.NOT_SIGNED_IN
        else -> Reason.FAILED
    }

    /** Width and height to scale a [width]×[height] frame to before upload. */
    fun uploadSize(width: Int, height: Int, maxPx: Int = UPLOAD_MAX_PX): Pair<Int, Int> {
        val longest = max(width, height)
        if (longest <= maxPx) return width to height
        val scale = maxPx.toDouble() / longest
        return (width * scale).roundToInt() to (height * scale).roundToInt()
    }

    private val PICTURE_TALK = Regex(
        """^(?:in\s+)?(?:the|this)\s+(?:image|photo|picture|photograph)(?:\s+(?:shows|depicts|contains|features)|\s*,)\s*""",
        RegexOption.IGNORE_CASE
    )
    private val BULLET = Regex("""^\s*(?:[-*•]|\d+[.)])\s+""")

    /**
     * Shapes the model's description for TTS. The user can't see a picture, so "the image
     * shows…" is noise; markdown would be read out as symbols; and a monologue is cut at a
     * sentence boundary rather than mid-word.
     */
    fun forSpeech(raw: String): String {
        val sentences = raw.lines()
            .map { it.replace("**", "").replace("__", "").replace("#", "") }
            .map { BULLET.replace(it, "").trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.last() in ".!?") it else "$it." }
        var text = sentences.joinToString(" ").replace(Regex("""\s+"""), " ").trim()
        if (text.isEmpty()) return ""

        text = PICTURE_TALK.replace(text, "").replaceFirstChar { it.uppercaseChar() }

        if (text.length > MAX_SPOKEN_CHARS) {
            val head = text.substring(0, MAX_SPOKEN_CHARS)
            val cut = maxOf(head.lastIndexOf(". "), head.lastIndexOf("! "), head.lastIndexOf("? "))
            text = if (cut > 0) head.substring(0, cut + 1) else head.substringBeforeLast(' ') + "."
        }
        return text
    }

    /**
     * What to say when the AI description is unavailable: why, then the best the phone can
     * do on its own — the object detector's nearest obstacle. Never just "error".
     */
    fun fallback(reason: Reason, nearestLabel: String?, nearestMetres: Float?): String {
        val why = when (reason) {
            Reason.OFFLINE -> "I can't describe the scene right now, I'm offline."
            Reason.NOT_SIGNED_IN -> "I can't describe the scene until you sign in to Drishya."
            Reason.NO_CAMERA -> "I can't get a picture from the camera right now."
            Reason.QUOTA -> "I've reached today's limit for scene descriptions."
            Reason.FAILED -> "I couldn't describe the scene this time."
        }
        val local = when {
            nearestLabel == null -> " I don't see any obstacles ahead."
            nearestMetres == null -> " Nearest thing ahead: ${article(nearestLabel)} $nearestLabel."
            else -> " Nearest thing ahead: ${article(nearestLabel)} $nearestLabel, " +
                "about ${nearestMetres.roundToInt().coerceAtLeast(1)} meters."
        }
        return why + local
    }

    private fun article(word: String): String =
        if (word.firstOrNull()?.lowercaseChar() in setOf('a', 'e', 'i', 'o', 'u')) "an" else "a"
}
