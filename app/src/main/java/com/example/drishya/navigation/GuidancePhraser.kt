package com.example.drishya.navigation

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Turns guidance into the words a blind walker hears.
 *
 * Rules, all pinned by GuidancePhraserTest:
 *  - Relative to the walker — left, right, ahead, behind. Never north/south/east/west:
 *    a compass point is useless without being able to see which way it is.
 *  - The call to act is the shortest sentence ("Turn left now."). Detail goes in the
 *    warning beforehand, when there is time to hear it.
 *  - Distances are rounded to what can be paced out; "87 meters" claims a precision GPS
 *    does not have.
 */
object GuidancePhraser {

    fun say(event: GuidanceEvent, destinationName: String = "your destination"): String = when (event) {
        is GuidanceEvent.Prepare ->
            "In ${distance(event.distanceM)}, ${turn(event.maneuver.type)}${onto(event.maneuver)}" +
                "${then(event.then)}."

        is GuidanceEvent.Execute ->
            capitalise("${turn(event.maneuver.type)} now${then(event.then)}.")

        is GuidanceEvent.ApproachingDestination -> buildString {
            append(capitalise(destinationName))
            append(" is about ${distance(event.distanceM)} ahead")
            event.side?.let { append(", on your ${it.word}") }
            append(".")
        }

        is GuidanceEvent.Arrived ->
            if (event.side != null) {
                "You have arrived. ${capitalise(destinationName)} is on your ${event.side.word}."
            } else {
                "You have arrived at $destinationName."
            }

        is GuidanceEvent.OffRoute -> "You've left the route. Finding a new one."

        GuidanceEvent.WrongDirection -> "You're walking away from the route. Turn around."

        is GuidanceEvent.OnTrack ->
            if (event.next != null && event.distanceToNextM != null) {
                "On track. In ${distance(event.distanceToNextM)}, " +
                    "${turn(event.next.type)}${onto(event.next)}."
            } else {
                "On track. ${distance(event.remainingM)} to go."
            }

        GuidanceEvent.GpsLost ->
            "GPS is weak here. Keep going carefully, I'll guide you again when it's back."

        GuidanceEvent.GpsRestored -> "GPS is back."
    }

    /**
     * The first thing said on a new route: how long it is, which way to start walking
     * relative to how the user is facing, and what comes first.
     *
     * [facingDeg] is null when no trustworthy heading exists (phone in a pocket, compass
     * uncalibrated). Then the honest instruction is to start walking — the tracker will say
     * within a few fixes if it is the wrong way.
     */
    fun departure(
        destinationName: String,
        totalM: Double,
        durationS: Int,
        routeBearingDeg: Double,
        facingDeg: Double?,
        street: String?,
        firstTurnM: Double?,
        /** False after a reroute: the walker already knows where they're going. */
        summary: Boolean = true
    ): String = buildString {
        if (summary) {
            append("Route to $destinationName: ${distance(totalM)}")
            minutes(durationS)?.let { append(", $it") }
            append(". ")
        } else {
            append("New route. ")
        }

        val along = street?.let { " along ${expand(it)}" }
        if (facingDeg == null) {
            append("Start walking${along ?: ""}. I'll tell you if it's the wrong way.")
        } else {
            val rel = OutdoorHeading.relativeAngle(facingDeg.toFloat(), routeBearingDeg.toFloat())
            val side = if (rel < 0) "left" else "right"
            append(
                when {
                    abs(rel) <= 25f -> "Walk straight ahead${along ?: ""}."
                    abs(rel) <= 60f -> "Bear slightly $side and walk${along ?: " ahead"}."
                    abs(rel) <= 135f -> "Turn to your $side and walk${along ?: " ahead"}."
                    else -> "Turn around and walk${along ?: " ahead"}."
                }
            )
        }
        append(" ")
        append(
            if (firstTurnM != null) "First turn in ${distance(firstTurnM)}."
            else "Your destination is in ${distance(totalM)}."
        )
    }

    /**
     * Guidance when no walking route could be fetched: where the destination is, as the
     * crow flies, relative to the walker. (That there's no route is said once, when the
     * fetch fails — not repeated in every update.) [relativeDeg] is the destination's bearing minus
     * the walker's facing (null when there is no trustworthy heading).
     */
    fun crowFlies(destinationName: String, distanceM: Double, relativeDeg: Double?): String {
        val head = "${capitalise(destinationName)} is ${distance(distanceM)} away"
        if (relativeDeg == null) return "$head in a straight line."
        val a = abs(relativeDeg)
        val where = when {
            a <= 30.0 -> "straight ahead"
            a <= 150.0 -> if (relativeDeg < 0) "to your left" else "to your right"
            else -> "behind you"
        }
        return "$head, $where."
    }

    /**
     * The answer to "how far?": distance and time left, then the next turn. Built from the
     * live route state, never from the last thing said — that could be a "Turn left now"
     * from a corner already behind the walker.
     */
    fun progressReport(
        destinationName: String,
        remainingM: Double,
        etaSeconds: Int,
        nextTurn: String?,
        nextTurnM: Double?
    ): String = buildString {
        append("${distance(remainingM)} to $destinationName")
        minutes(etaSeconds)?.let { append(", $it") }
        append(". ")
        if (nextTurn != null && nextTurnM != null) {
            append("Next, in ${distance(nextTurnM)}, $nextTurn.")
        } else {
            append("No more turns.")
        }
    }

    /** "turn left onto Tolstoy Marg" — the next turn, for "what's my next turn". */
    fun maneuverPhrase(m: Maneuver): String = turn(m.type) + onto(m)

    /** Rounded for walking: exact under 20 m, to 5 m under 50, to 10 m under a kilometre. */
    fun distance(metres: Double): String = when {
        metres >= 1000.0 -> "%.1f kilometers".format(java.util.Locale.US, metres / 1000.0)
        metres >= 50.0 -> "${(metres / 10.0).roundToInt() * 10} meters"
        metres >= 20.0 -> "${(metres / 5.0).roundToInt() * 5} meters"
        metres < 1.5 -> "1 meter"
        else -> "${metres.roundToInt()} meters"
    }

    fun minutes(seconds: Int): String? = when {
        seconds <= 0 -> null
        seconds < 60 -> "under a minute"
        else -> (seconds / 60.0).roundToInt().let { if (it == 1) "about 1 minute" else "about $it minutes" }
    }

    /** Lower-case turn phrase for the maneuver. */
    fun turn(type: ManeuverType): String = when (type) {
        ManeuverType.LEFT -> "turn left"
        ManeuverType.RIGHT -> "turn right"
        ManeuverType.SLIGHT_LEFT -> "bear left"
        ManeuverType.SLIGHT_RIGHT -> "bear right"
        ManeuverType.SHARP_LEFT -> "turn sharply left"
        ManeuverType.SHARP_RIGHT -> "turn sharply right"
        ManeuverType.KEEP_LEFT -> "keep left"
        ManeuverType.KEEP_RIGHT -> "keep right"
        ManeuverType.UTURN -> "turn around"
        ManeuverType.ROUNDABOUT -> "go around the roundabout"
        ManeuverType.DEPART, ManeuverType.STRAIGHT, ManeuverType.ARRIVE, ManeuverType.OTHER ->
            "continue straight"
    }

    private fun onto(m: Maneuver): String = m.street?.let { " onto ${expand(it)}" } ?: ""

    private fun then(m: Maneuver?): String = m?.let { ", then ${turn(it.type)}" } ?: ""

    private val Side.word: String get() = if (this == Side.LEFT) "left" else "right"

    private val ABBREVIATIONS = listOf(
        Regex("""\bRd\b\.?""") to "Road",
        Regex("""\bSt\b\.?""") to "Street",
        Regex("""\bAve\b\.?""") to "Avenue",
        Regex("""\bMkt\b\.?""") to "Market",
        Regex("""\bHwy\b\.?""") to "Highway"
    )

    /** Street abbreviations read badly aloud ("M G R D"); spell them out. */
    fun expand(street: String): String =
        ABBREVIATIONS.fold(street) { s, (re, full) -> re.replace(s, full) }

    private fun capitalise(s: String): String = s.replaceFirstChar { it.uppercaseChar() }
}
