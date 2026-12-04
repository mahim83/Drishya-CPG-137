package com.example.drishya.vision

import kotlin.math.abs
import kotlin.math.roundToInt

/** One object the detector saw, of any class. [distanceM] is null when it can't be ranged. */
data class SeenObject(
    val label: String,
    val confidence: Float,
    /** -1 = left edge of the frame, 0 = centre, +1 = right edge. */
    val horizontalOffset: Float,
    val distanceM: Float?
)

/**
 * The on-device answer to "what object is in front of me": what the YOLO model sees, said
 * as one sentence — "I can see a chair ahead, about 2 meters away, a laptop on your left,
 * and 2 people on your right."
 *
 * Deliberately NOT the AI scene description ("what scene is in front of me", which goes to
 * OpenAI): this is instant, works offline, costs nothing, and the photo never leaves the
 * phone. It names things; it does not describe the room.
 *
 * Pure Kotlin, JVM-tested (ObjectInventoryTest).
 */
object ObjectInventory {

    /** Kinds of object named per answer. Past three, nobody remembers the first. */
    const val MAX_KINDS = 3

    const val NOTHING_SEEN =
        "I don't see any objects I recognise. Point the camera straight ahead and ask again."

    fun describe(objects: List<SeenObject>): String {
        if (objects.isEmpty()) return NOTHING_SEEN

        // One entry per kind of object: its count, and where the nearest (or, unranged,
        // the most central) one is.
        val groups = objects.groupBy { it.label }.map { (label, all) ->
            val lead = all.minWithOrNull(compareBy<SeenObject>({ it.distanceM ?: Float.MAX_VALUE }, { abs(it.horizontalOffset) }))!!
            Group(label, all.size, lead)
        }
            // Nearest first; things that can't be ranged after ranged ones, centre first.
            .sortedWith(compareBy({ it.lead.distanceM ?: Float.MAX_VALUE }, { abs(it.lead.horizontalOffset) }))
            .take(MAX_KINDS)

        val parts = groups.map { g -> "${counted(g)} ${where(g.lead)}" }
        return "I can see " + joinSpoken(parts) + "."
    }

    private data class Group(val label: String, val count: Int, val lead: SeenObject)

    private fun counted(g: Group): String {
        val name = spokenName(g.label)
        return if (g.count == 1) "${article(name)} $name" else "${g.count} ${plural(name)}"
    }

    private fun where(o: SeenObject): String {
        val side = when {
            o.horizontalOffset < -SIDE_THRESHOLD -> "on your left"
            o.horizontalOffset > SIDE_THRESHOLD -> "on your right"
            else -> "ahead"
        }
        val d = o.distanceM ?: return side
        val m = d.roundToInt()
        return when {
            d < 0.8f -> "$side, very close"
            m <= 1 -> "$side, about 1 meter away"
            else -> "$side, about $m meters away"
        }
    }

    private fun joinSpoken(parts: List<String>): String = when (parts.size) {
        1 -> parts[0]
        // "a book ahead, very close and a phone" made the phone sound very close too; once a
        // part has its own comma, the "and" needs one as well (field log, Dec 2026).
        2 -> if (parts[0].contains(',')) "${parts[0]}, and ${parts[1]}" else "${parts[0]} and ${parts[1]}"
        else -> parts.dropLast(1).joinToString(", ") + ", and " + parts.last()
    }

    /** COCO labels as people say them. */
    fun spokenName(label: String): String = SPOKEN_NAMES[label] ?: label

    private fun article(name: String): String = if (name.first().lowercaseChar() in "aeiou") "an" else "a"

    private fun plural(name: String): String {
        IRREGULAR_PLURALS[name]?.let { return it }
        val last = name.substringAfterLast(' ')
        val head = name.dropLast(last.length)
        val p = when {
            last.endsWith("s") || last.endsWith("x") || last.endsWith("ch") || last.endsWith("sh") -> last + "es"
            last.endsWith("y") && last.length > 1 && last[last.length - 2] !in "aeiou" -> last.dropLast(1) + "ies"
            else -> last + "s"
        }
        return head + p
    }

    /** Beyond a third of the frame from centre counts as off to one side. */
    private const val SIDE_THRESHOLD = 0.33f

    private val SPOKEN_NAMES = mapOf(
        "tv" to "TV",
        "cell phone" to "phone",
        "dining table" to "table",
        "potted plant" to "plant",
        "sports ball" to "ball",
        "hair drier" to "hair dryer",
        "wine glass" to "glass",
        "motorcycle" to "motorbike",
        "laptop" to "laptop",
        "remote" to "remote control"
    )

    private val IRREGULAR_PLURALS = mapOf(
        "person" to "people",
        "mouse" to "mice",
        "knife" to "knives",
        "sheep" to "sheep",
        "skis" to "skis",
        "scissors" to "scissors",
        "TV" to "TVs"
    )
}
