package com.example.drishya.navigation

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Something the walker should be told. Phrasing is [GuidancePhraser]'s job, not this one's. */
sealed class GuidanceEvent {
    /** A turn is coming up: time to get ready. [then] is a second turn right after it. */
    data class Prepare(val maneuver: Maneuver, val distanceM: Double, val then: Maneuver?) : GuidanceEvent()

    /** Turn now. */
    data class Execute(val maneuver: Maneuver, val then: Maneuver?) : GuidanceEvent()

    data class ApproachingDestination(val distanceM: Double, val side: Side?) : GuidanceEvent()

    data class Arrived(val side: Side?) : GuidanceEvent()

    /** The walker has left the planned path; the caller should re-plan. */
    data class OffRoute(val distanceM: Double) : GuidanceEvent()

    /** The walker is heading back the way they came. */
    object WrongDirection : GuidanceEvent()

    /** A long quiet stretch: confirm all is well and say what comes next. */
    data class OnTrack(val next: Maneuver?, val distanceToNextM: Double?, val remainingM: Double) : GuidanceEvent()

    /** Position has been unusable for a while; guidance is paused, not dead. */
    object GpsLost : GuidanceEvent()

    object GpsRestored : GuidanceEvent()
}

/**
 * Follows a walker along a [WalkingRoute] one GPS fix at a time and decides what they need
 * to hear. Pure Kotlin, clocked by the fixes themselves — every behaviour below is tested by
 * walking scripted fixes through it (see RouteTrackerTest).
 *
 * ── Why distance ALONG the route ──
 * The previous engine waited for a fix to land inside a 12 m circle around each corner.
 * Fixes arrive every few seconds and are routinely 10–20 m out, so a corner was easily
 * walked past without ever being "reached" — and since the engine never moved on, every
 * later turn of the journey went unannounced. Here each fix is snapped onto the route, and
 * a turn is due when the snapped position gets close to or passes it. Passing is
 * unmissable: progress along a line only grows.
 *
 * ── Why the cues scale with walking speed ──
 * A warning is only useful if there is pavement left to act on it, and a fix is already a
 * second or two old when it arrives. Cue distances are therefore "this many seconds of
 * walking, but never less than N metres", and the expected GPS lag is subtracted first.
 */
class RouteTracker(private val route: WalkingRoute) {

    /** One position. [accuracyM] is the receiver's own 68% radius. */
    data class Fix(val lat: Double, val lng: Double, val accuracyM: Float, val timeMs: Long)

    data class Progress(
        val alongM: Double,
        val remainingM: Double,
        val etaSeconds: Int,
        val nextManeuver: Maneuver?,
        val distanceToNextM: Double?,
        val offRoute: Boolean,
        val arrived: Boolean
    )

    private val geometry = RouteGeometry(route.path)

    /** Maneuvers that need the walker to do something, with their distance along the route. */
    private val cues: List<Pair<Maneuver, Double>> = buildList {
        var previous = 0.0
        for (m in route.maneuvers) {
            if (!m.type.needsAction) continue
            val along = geometry.project(m.at, minAlongM = previous).alongM
            add(m to along)
            previous = along
        }
    }

    private val destinationSide: Side? = route.destinationSide ?: sideOfDestination()

    // ── State ──
    private var started = false
    private var along = 0.0
    private var maxAlong = 0.0
    private var lastGoodFixMs = 0L
    private var speedMps = DEFAULT_SPEED_MPS

    /** Index into [cues] of the next turn not yet called. */
    private var nextCue = 0
    private val prepared = HashSet<Int>()

    private var offRouteFixes = 0
    private var offRouteSinceMs = 0L
    private var offRouteReported = false
    private var lastCrossTrackM = 0.0

    private var backwardFixes = 0
    private var lastWrongWayMs = Long.MIN_VALUE / 2
    private var behindStartFixes = 0
    private var lastBehindStartM = 0.0

    private var poorSinceMs = -1L
    private var gpsLostReported = false

    private var approachReported = false
    private var arrived = false

    private var lastEventMs = 0L
    private var alongAtLastEvent = 0.0

    val progress: Progress
        get() {
            val remaining = max(0.0, geometry.lengthM - along)
            val next = cues.getOrNull(nextCue)
            return Progress(
                alongM = along,
                remainingM = remaining,
                etaSeconds = eta(remaining),
                nextManeuver = next?.first,
                distanceToNextM = next?.let { max(0.0, it.second - along) },
                offRoute = offRouteReported,
                arrived = arrived
            )
        }

    /** True when the route has a usable path. Without one only crow-flies guidance works. */
    val isTrackable: Boolean get() = geometry.points.size >= 2

    fun update(fix: Fix): List<GuidanceEvent> {
        if (arrived || !isTrackable) return emptyList()
        val events = ArrayList<GuidanceEvent>(2)
        val now = fix.timeMs
        val p = Geo.LatLng(fix.lat, fix.lng)

        // ── Unusable fix: hold position, and say so once if it lasts ──
        if (fix.accuracyM > POOR_ACCURACY_M) {
            if (poorSinceMs < 0) poorSinceMs = now
            if (!gpsLostReported && started && now - poorSinceMs >= GPS_LOST_AFTER_MS) {
                gpsLostReported = true
                events.add(GuidanceEvent.GpsLost)
            }
            return stamp(events, now)
        }
        poorSinceMs = -1L
        if (gpsLostReported) {
            gpsLostReported = false
            events.add(GuidanceEvent.GpsRestored)
        }

        // ── Snap onto the route ──
        val dtS = if (started) (now - lastGoodFixMs) / 1000.0 else 0.0
        val offThreshold = (OFF_ROUTE_ACCURACY_FACTOR * fix.accuracyM)
            .coerceIn(OFF_ROUTE_MIN_M, OFF_ROUTE_MAX_M)
        var snap = if (!started) {
            geometry.project(p)
        } else {
            geometry.project(
                p,
                minAlongM = along - (BACKWARD_WINDOW_M + fix.accuracyM),
                maxAlongM = along + max(MIN_FORWARD_WINDOW_M, dtS * MAX_SPEED_MPS + fix.accuracyM + 20.0)
            )
        }
        if (started && snap.crossTrackM > offThreshold) {
            // Rejoined the route somewhere outside the window (a shortcut, a long gap)?
            val global = geometry.project(p)
            if (global.crossTrackM <= offThreshold) snap = global
        }
        lastCrossTrackM = snap.crossTrackM

        // ── Behind the start: they set off the wrong way ──
        val behindStart = behindStartM(p)
        if (behindStart > 0.0) {
            val growing = behindStart > lastBehindStartM + 2.0
            behindStartFixes = if (behindStart > max(BEHIND_START_MIN_M, fix.accuracyM.toDouble()) && growing)
                behindStartFixes + 1 else behindStartFixes
            lastBehindStartM = behindStart
            if (behindStartFixes >= BACKWARD_FIXES && now - lastWrongWayMs >= WRONG_WAY_COOLDOWN_MS) {
                lastWrongWayMs = now
                behindStartFixes = 0
                events.add(GuidanceEvent.WrongDirection)
            }
            started = true
            lastGoodFixMs = now
            return stamp(events, now)
        }
        behindStartFixes = 0
        lastBehindStartM = 0.0

        // ── Off the route ──
        if (snap.crossTrackM > offThreshold) {
            if (offRouteFixes == 0) offRouteSinceMs = now
            offRouteFixes++
            // Both a count AND a duration: at one fix a second, three fixes is only a
            // multipath burst off a building, not a walker who has left the street.
            if (offRouteFixes >= OFF_ROUTE_FIXES &&
                now - offRouteSinceMs >= OFF_ROUTE_MIN_DURATION_MS &&
                !offRouteReported
            ) {
                offRouteReported = true
                events.add(GuidanceEvent.OffRoute(snap.crossTrackM))
            }
            // Position along the route is meaningless while off it; hold it.
            if (!started) started = true
            lastGoodFixMs = now
            return stamp(events, now)
        }
        offRouteFixes = 0
        offRouteReported = false

        // ── Progress and walking speed ──
        val newAlong = snap.alongM
        if (started && dtS > 0.5) {
            val delta = newAlong - along
            if (delta > 0) {
                val instant = (delta / dtS).coerceIn(MIN_SPEED_MPS, MAX_SPEED_MPS)
                speedMps = SPEED_SMOOTHING * instant + (1 - SPEED_SMOOTHING) * speedMps
            }
        }

        if (!started) {
            started = true
            along = newAlong
            maxAlong = newAlong
            lastEventMs = now
            alongAtLastEvent = newAlong
            // Turns already behind the user when guidance starts are not news.
            while (nextCue < cues.size && cues[nextCue].second <= newAlong + executeDistance()) nextCue++
            lastGoodFixMs = now
            return events
        }

        // ── Heading back down the route ──
        if (newAlong < maxAlong - max(BACKWARD_MIN_M, fix.accuracyM.toDouble())) {
            backwardFixes++
            if (backwardFixes >= BACKWARD_FIXES && now - lastWrongWayMs >= WRONG_WAY_COOLDOWN_MS) {
                lastWrongWayMs = now
                events.add(GuidanceEvent.WrongDirection)
            }
        } else {
            backwardFixes = 0
        }

        along = newAlong
        maxAlong = max(maxAlong, newAlong)
        lastGoodFixMs = now

        addTurnCues(events)
        addDestinationCues(events, p, fix.accuracyM)
        if (events.isEmpty()) addReassurance(events, now)
        return stamp(events, now)
    }

    private fun addTurnCues(events: MutableList<GuidanceEvent>) {
        if (nextCue >= cues.size) return
        val lead = speedMps * GPS_LAG_S
        val position = maxAlong

        // Every turn already passed or within calling distance. Only the furthest gets
        // spoken: after a long GPS gap, reciting three turns the user has already taken
        // is noise, and only the one at hand is actionable.
        var due = -1
        while (nextCue < cues.size && cues[nextCue].second - position - lead <= executeDistance()) {
            due = nextCue
            nextCue++
        }
        if (due >= 0) {
            val (maneuver, alongAt) = cues[due]
            val then = cues.getOrNull(due + 1)?.takeIf { it.second - alongAt <= CHAIN_M }
            if (then != null) prepared.add(due + 1)
            events.add(GuidanceEvent.Execute(maneuver, then?.first))
            return
        }

        val (maneuver, alongAt) = cues[nextCue]
        val toGo = alongAt - position
        if (nextCue !in prepared && toGo - lead <= prepareDistance()) {
            prepared.add(nextCue)
            val then = cues.getOrNull(nextCue + 1)?.takeIf { it.second - alongAt <= CHAIN_M }
            if (then != null) prepared.add(nextCue + 1)
            events.add(GuidanceEvent.Prepare(maneuver, toGo, then?.first))
        }
    }

    private fun addDestinationCues(events: MutableList<GuidanceEvent>, p: Geo.LatLng, accuracyM: Float) {
        val remaining = geometry.lengthM - along
        val arriveRadius = min(ARRIVE_MAX_M, max(ARRIVE_MIN_M, accuracyM.toDouble()))
        val nearDestination = Geo.distanceM(p, route.destination) <= ARRIVE_STRAIGHT_M &&
            remaining <= APPROACH_M
        if (remaining <= arriveRadius || nearDestination) {
            arrived = true
            events.add(GuidanceEvent.Arrived(destinationSide))
            return
        }
        if (!approachReported && remaining <= APPROACH_M && nextCue >= cues.size) {
            approachReported = true
            events.add(GuidanceEvent.ApproachingDestination(remaining, destinationSide))
        }
    }

    private fun addReassurance(events: MutableList<GuidanceEvent>, now: Long) {
        if (now - lastEventMs < REASSURE_SILENCE_MS) return
        if (along - alongAtLastEvent < REASSURE_MIN_WALKED_M) return
        val next = cues.getOrNull(nextCue)
        val toNext = next?.let { it.second - along }
        if (toNext != null && toNext <= prepareDistance() * 2) return // a cue is coming anyway
        events.add(GuidanceEvent.OnTrack(next?.first, toNext, geometry.lengthM - along))
    }

    private fun stamp(events: List<GuidanceEvent>, now: Long): List<GuidanceEvent> {
        if (events.isNotEmpty()) {
            lastEventMs = now
            alongAtLastEvent = along
        }
        return events
    }

    private fun executeDistance(): Double = max(EXECUTE_MIN_M, speedMps * EXECUTE_S)
    private fun prepareDistance(): Double = max(PREPARE_MIN_M, speedMps * PREPARE_S)

    /** The routing service's own pace for this path, scaled to what's left. */
    private fun eta(remaining: Double): Int {
        val length = geometry.lengthM
        return if (route.durationSeconds > 0 && length > 0) {
            (route.durationSeconds * remaining / length).roundToInt()
        } else {
            (remaining / speedMps).roundToInt()
        }
    }

    /** Metres behind the start of the route, measured along its first leg; 0 if not. */
    private fun behindStartM(p: Geo.LatLng): Double {
        val pts = geometry.points
        val (bx, by) = Geo.local(pts[0], pts[1])
        val len = kotlin.math.sqrt(bx * bx + by * by)
        if (len <= 0.0) return 0.0
        val (px, py) = Geo.local(pts[0], p)
        val along = (px * bx + py * by) / len
        return if (along < 0.0) -along else 0.0
    }

    /** Which side the destination lies on, from where it sits relative to the path's end. */
    private fun sideOfDestination(): Side? {
        val pts = route.path
        if (pts.size < 2) return null
        val end = pts.last()
        val (dx, dy) = Geo.local(end, route.destination)
        if (dx * dx + dy * dy < 25.0) return null // on the path's end: no side to speak of
        val (bx, by) = Geo.local(pts[pts.size - 2], end)
        val cross = bx * dy - by * dx
        return if (cross > 0) Side.LEFT else Side.RIGHT
    }

    private companion object {
        const val DEFAULT_SPEED_MPS = 1.3
        const val MIN_SPEED_MPS = 0.4
        const val MAX_SPEED_MPS = 2.5
        const val SPEED_SMOOTHING = 0.3

        /** A fix is a second or two old when it arrives; cues are brought forward by this. */
        const val GPS_LAG_S = 1.5

        /** "Turn now": four seconds of walking, never under 8 m. */
        const val EXECUTE_S = 4.0
        const val EXECUTE_MIN_M = 8.0

        /** "In 30 metres…": about 25 seconds of walking, never under 35 m. */
        const val PREPARE_S = 25.0
        const val PREPARE_MIN_M = 35.0

        /** Two turns this close are one instruction: "turn right, then left". */
        const val CHAIN_M = 30.0

        /** Fixes worse than this are not used for guidance at all. */
        const val POOR_ACCURACY_M = 35f
        const val GPS_LOST_AFTER_MS = 15_000L

        /** Off-route threshold: 1.5× the fix's accuracy, kept between 25 and 50 m. */
        const val OFF_ROUTE_ACCURACY_FACTOR = 1.5
        const val OFF_ROUTE_MIN_M = 25.0
        const val OFF_ROUTE_MAX_M = 50.0
        const val OFF_ROUTE_FIXES = 3
        const val OFF_ROUTE_MIN_DURATION_MS = 8_000L

        const val BACKWARD_WINDOW_M = 25.0
        const val MIN_FORWARD_WINDOW_M = 60.0
        const val BACKWARD_MIN_M = 20.0
        const val BACKWARD_FIXES = 3
        const val BEHIND_START_MIN_M = 10.0
        const val WRONG_WAY_COOLDOWN_MS = 30_000L

        const val APPROACH_M = 40.0
        const val ARRIVE_MIN_M = 10.0
        const val ARRIVE_MAX_M = 20.0
        const val ARRIVE_STRAIGHT_M = 15.0

        /** Reassure after 90 s of silence and at least 100 m walked. */
        const val REASSURE_SILENCE_MS = 90_000L
        const val REASSURE_MIN_WALKED_M = 100.0
    }
}
