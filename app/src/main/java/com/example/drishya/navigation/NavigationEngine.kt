package com.example.drishya.navigation

import android.content.Context
import android.location.Location
import android.util.Log
import com.example.drishya.core.DrishyaState
import com.example.drishya.core.TraceRecorder
import com.example.drishya.speech.EarconPlayer
import com.example.drishya.speech.SpeakerManager
import com.example.drishya.speech.SpeechClass
import com.example.drishya.vision.VisionManager
import kotlin.math.roundToInt

/**
 * Handles distance tracking calculations and triggers voice alerts at geofencing milestones
 * to guide the user towards their designated navigation goal (outdoor GPS) or their indoor
 * destination (closed-loop graph routing, see IndoorRouter).
 *
 * Speech goes through SpeakerManager priority classes: navigation instructions and
 * corrections are INSTRUCTION, periodic progress reports are PROGRESS — so a routine
 * update can never talk over a turn instruction. Obstacle/face announcements live in
 * announce/AnnouncerPolicy, which owns ALL proactive non-guidance speech.
 */
class NavigationEngine(
    private val speakerManager: SpeakerManager,
    private val visionManager: VisionManager,
    context: Context,
    private val earconPlayer: EarconPlayer? = null
) {

    private val TAG = "NavigationEngine"
    private val indoorRouter = IndoorRouter(context)
    private val outdoorRouteProvider = OutdoorRouteProvider()

    // Real walking maneuvers for the active outdoor goal (null = none fetched → the
    // straight-line distance announcements below are the only guidance, as before).
    @Volatile
    private var outdoorSteps: List<OutdoorRouteProvider.OutdoorStep>? = null

    /** Fired when an indoor route completes, so a waiting street leg can announce itself. */
    @Volatile
    var onIndoorArrival: (() -> Unit)? = null

    /** Absolute facing, so a maneuver can be described as a SIDE rather than a street
     * name. Set by the service while outdoors; null indoors. */
    @Volatile
    var outdoorHeading: OutdoorHeading? = null

    /**
     * How far along a maneuver's countdown each step has got, so each stage is spoken once
     * rather than on every GPS tick inside its radius.
     */
    private val maneuverStage = HashMap<Int, Int>()

    /** When the outdoor lane last said anything, so silence can be broken deliberately. */
    private var lastOutdoorSpeechMs = 0L

    /** The planned path, used to notice the user has left it (see checkOffRoute). */
    private var outdoorPath: List<OutdoorRouteProvider.RoutePoint> = emptyList()

    /** The fetched route's own figures, used to scale the ETA as distance falls. */
    private var routeTotalM = 0f
    private var routeTotalSeconds = 0

    /** Consecutive GPS fixes seen off the path; one bad fix is never enough to act on. */
    private var offRouteFixes = 0
    private var lastRerouteAtMs = 0L
    private var rerouteInFlight = false

    @Volatile
    private var outdoorStepIndex = 0

    // ── Maneuver countdown ranges ──
    // Three stages a walker can actually use: far enough to prepare, near enough to still
    // matter, and the cue to turn. Tuned for walking pace, not driving.
    private val OUTDOOR_FAR_M = 100.0f
    private val OUTDOOR_NEAR_M = 30.0f
    private val OUTDOOR_EXECUTE_M = 12.0f

    /** Countdown stages, ordered so a maneuver never repeats a stage it has passed. */
    private val STAGE_NONE = 0
    private val STAGE_FAR = 1
    private val STAGE_NEAR = 2
    private val STAGE_EXECUTE = 3

    /** How long the outdoor lane may stay silent before it reassures the user. */
    private val OUTDOOR_REASSURE_INTERVAL_MS = 30_000L

    /** Metres off the planned path before the user is considered to have left it. GPS in
     * a street canyon is routinely 10-20 m out, so the bar has to clear that noise. */
    private val OFF_ROUTE_THRESHOLD_M = 30.0f

    /** Consecutive off-path fixes required — one multipath spike must never reroute. */
    private val OFF_ROUTE_CONSECUTIVE_FIXES = 2

    /** Minimum gap between reroutes, so a genuinely lost user isn't buried in re-planning. */
    private val REROUTE_COOLDOWN_MS = 12_000L

    /** Metres per degree of latitude; longitude is scaled by cos(latitude). */
    private val METRES_PER_DEGREE = 111_320.0

    // Tracks the last distance announced to the user to prevent continuous audio description overload
    private var lastAnnouncedDistance: Float = -1f
    private var lastIndoorDirections: String? = null

    // NOTE: obstacle alerting moved to announce/AnnouncerPolicy — detections now flow
    // into WorldModel and ONE policy decides all proactive speech. This engine keeps
    // only the route-guidance side, plus the suppression window below so an emergency
    // announcement still quiets routine guidance for a beat.

    // OCR text recalibration cooldown: prevents repeated announcements when camera continuously reads the same sign
    private val lastOcrCalibrationTimes = mutableMapOf<String, Long>()
    private val OCR_CALIBRATION_COOLDOWN_MS = 10000L // 10 seconds cooldown per landmark

    // Reading the FINAL destination's sign only counts once the route says we're close
    // (or the router is lost) — OCR can read a sign from far away, and snapping to it
    // early would fake an arrival. Intermediate waypoint signs are always accepted.
    private val FINAL_SIGN_ACCEPT_DISTANCE_M = 8.0f

    // Emergency suppression window to prevent metric updates from immediately interrupting an obstacle alert
    private var emergencySuppressionEndTime = 0L

    // Tracks which voice-command goal is currently being routed indoors, so a route is
    // (re)planned exactly once per new goal rather than on every single step.
    private var lastKnownIndoorGoal: String? = null

    // Periodic progress updates: if the user has heard nothing for this long while a
    // route is active, proactively re-announce where they are and what's left.
    private var lastNavSpeechTimeMs = 0L
    private val PROGRESS_UPDATE_INTERVAL_MS = 15000L

    /** Optional trace sink: goal activations and OCR fixes are the ground-truth markers
     * that offline replays measure position error against. */
    @Volatile
    var traceRecorder: TraceRecorder? = null

    /**
     * Fired whenever a brand-new indoor goal starts routing. The Boolean is true for the
     * FIRST goal of a session — the only time the heading baseline should be re-anchored
     * to the user's current facing; chained goals keep the baseline so map bearings stay
     * comparable across routes (see IndoorRouter heading-frame docs).
     */
    var onNewIndoorGoalStarted: ((Boolean) -> Unit)? = null

    /**
     * Exposes the indoor routing graph/state for core sensor components.
     */
    fun getIndoorRouter(): IndoorRouter {
        return indoorRouter
    }

    /**
     * True while OCR frames can materially improve navigation — relocalizing after LOST,
     * or close enough to the destination that its sign confirms arrival. Drives the
     * vision frame scheduler's hazard/OCR split (see VisionManager.ocrDemand).
     */
    fun isOcrValuableNow(): Boolean {
        if (!DrishyaState.isNavigating) return false
        if (indoorRouter.isLost()) return true
        val remaining = indoorRouter.remainingDistance() ?: return false
        return remaining <= FINAL_SIGN_ACCEPT_DISTANCE_M
    }

    /**
     * Processes new GPS location coordinates. If navigation is active, checks geofencing triggers.
     * Fallback System: If GPS coordinates are zero/missing, immediately hand execution to IndoorRouter.
     */
    fun processLocationUpdate(latitude: Double, longitude: Double) {
        if (!DrishyaState.isNavigating) {
            lastAnnouncedDistance = -1f
            return
        }

        if (System.currentTimeMillis() < emergencySuppressionEndTime) {
            return // Suppress metric updates during an emergency warning
        }

        // Which engine guides is decided by the DESTINATION, not by where the user is: a
        // goal with real coordinates is a street address and needs GPS, one without is a
        // room on the indoor graph. The environment decides the handoff (see
        // JourneyCoordinator); it must not also override the route already running, or a
        // patchy fix inside a doorway would silently swap engines mid-instruction.
        val destLat = DrishyaState.destinationLatitude
        val destLng = DrishyaState.destinationLongitude
        if (latitude == 0.0 || longitude == 0.0 || (destLat == 0.0 && destLng == 0.0)) {
            handleIndoorNavigation()
            return
        }

        // Calculate distance using Android's built-in Geodetic WGS84 ellipsoid model
        val results = FloatArray(1)
        try {
            Location.distanceBetween(latitude, longitude, destLat, destLng, results)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid coordinates passed to distance calculation: ${e.message}")
            return
        }

        val distance = results[0]
        Log.d(TAG, "Current distance to ${DrishyaState.activeGoal}: ${distance}m")

        // Real footpath maneuvers (when a route was fetched) fire as their trigger
        // points are reached; the straight-line milestones below stay as the fallback
        // rhythm and overall-progress signal.
        announceOutdoorManeuvers(latitude, longitude)

        // Count the route DOWN as they walk it. Without this the distance and ETA stayed
        // at whatever the route was when it was fetched, for the entire journey.
        updateRouteProgress(latitude, longitude)

        // Walked off the planned footpath? Re-plan from the real position.
        checkOffRoute(latitude, longitude)

        // Arrival detection: 5-meter radius
        if (distance <= 5.0f) {
            val destinationName = DrishyaState.activeGoal
            speakerManager.speak(
                "You've arrived at $destinationName. Look around you for the entrance.",
                SpeechClass.INSTRUCTION
            )
            DrishyaState.setNavigationGoal("NONE")
            lastAnnouncedDistance = -1f
            clearOutdoorRoute()
            indoorRouter.resetPosition()
        } else if (outdoorSteps != null) {
            // A real route is guiding: its countdown and reassurance own the voice. The
            // straight-line milestone below would talk over them with a DIFFERENT number
            // — crow-flies distance, not route distance — which is how the same walk ended
            // up being narrated twice with two disagreeing figures.
            speakOutdoorReassurance(latitude, longitude)
        } else {
            // No route (offline, or routing failed): fall back to crow-flies milestones,
            // which is all that can honestly be offered.
            if (lastAnnouncedDistance < 0f || lastAnnouncedDistance - distance >= 25.0f) {
                speakerManager.speak(
                    "${roundedDistancePhrase(distance)} to ${DrishyaState.activeGoal}, in a straight line.",
                    SpeechClass.PROGRESS
                )
                lastAnnouncedDistance = distance
            }
        }
    }

    /** Requests real walking maneuvers for the active outdoor goal from the user's
     * current fix. Skipped silently when GPS hasn't produced a position yet. */
    private fun fetchOutdoorRoute() {
        clearOutdoorRoute()
        val fromLat = DrishyaState.currentLatitude
        val fromLng = DrishyaState.currentLongitude
        if (fromLat == 0.0 && fromLng == 0.0) return
        val goalAtRequest = DrishyaState.activeGoal
        outdoorRouteProvider.fetchWalkingRoute(
            fromLat, fromLng,
            DrishyaState.destinationLatitude, DrishyaState.destinationLongitude
        ) { route ->
            // The user may have cancelled or switched goals while the request ran.
            if (route == null || !DrishyaState.isNavigating || DrishyaState.activeGoal != goalAtRequest) {
                rerouteInFlight = false
                return@fetchWalkingRoute
            }
            outdoorSteps = route.steps
            outdoorPath = route.path
            outdoorStepIndex = 0
            maneuverStage.clear()
            lastOutdoorSpeechMs = System.currentTimeMillis()
            routeTotalM = route.totalDistanceM
            routeTotalSeconds = route.durationSeconds
            // Mirror the route for the map screen to draw.
            DrishyaState.updateOutdoorRoute(
                path = route.path.map { it.lat to it.lng },
                remainingM = route.totalDistanceM,
                etaSeconds = route.durationSeconds,
                destination = DrishyaState.activeGoal,
                destinationAt = DrishyaState.destinationLatitude to DrishyaState.destinationLongitude
            )
            offRouteFixes = 0
            rerouteInFlight = false
            // Speak the departure instruction right away; later maneuvers fire by radius.
            // ── Departure ──
            // The hardest moment of the whole walk. The user is standing still, so there
            // is no GPS course to orient them, and "head north on Nehru Road" is useless
            // without knowing which way north is. So the compass point is spoken FIRST,
            // and it comes from the magnetometer — the one situation outdoors where the
            // compass is the only source that works.
            route.steps.firstOrNull()?.let { first ->
                val bearing = OutdoorHeading.bearingBetween(
                    DrishyaState.currentLatitude, DrishyaState.currentLongitude,
                    first.lat, first.lng
                )
                val turn = outdoorHeading?.turnTowards(bearing)
                val start = buildString {
                    append("Start by heading ${OutdoorHeading.compassPoint(bearing)}")
                    if (turn != null) append(", which is $turn")
                    append(". ")
                    append(first.instruction)
                }
                speakOutdoor(start)
                outdoorStepIndex = 1
            }
        }
    }

    /**
     * Announces maneuvers in TWO stages, which is how a pedestrian can actually use them.
     *
     * A single alert fired at the corner is too late to act on — a blind walker needs the
     * warning while there is still pavement to react on, then a confirmation at the point
     * itself. So each maneuver gets "in 30 metres, turn left" first and the plain
     * instruction when they arrive at it.
     *
     * Where an absolute heading is available, the turn is also described as a SIDE relative
     * to the way they are facing. "Turn left onto Nehru Road" assumes they can read the
     * sign; "the turn is on your left" is actionable without sight.
     */
    private fun announceOutdoorManeuvers(latitude: Double, longitude: Double) {
        val steps = outdoorSteps ?: return
        while (outdoorStepIndex < steps.size) {
            val step = steps[outdoorStepIndex]
            val d = FloatArray(1)
            try {
                Location.distanceBetween(latitude, longitude, step.lat, step.lng, d)
            } catch (e: IllegalArgumentException) {
                return
            }
            val distance = d[0]

            // Mirror the next maneuver for the map's bottom sheet, whether or not it is
            // close enough to speak about yet.
            if (!step.isArrival) {
                DrishyaState.updateNextManeuver(step.instruction, distance)
            }

            val reached = maneuverStage[outdoorStepIndex] ?: STAGE_NONE

            // ── The countdown ──
            // Three stages, not one, because a pedestrian needs different things at
            // different ranges: time to prepare, a reminder while there is still pavement
            // to react on, and the cue to actually turn. A single alert at the corner is
            // useless to someone who cannot see the corner coming.
            val stage = when {
                distance <= OUTDOOR_EXECUTE_M -> STAGE_EXECUTE
                distance <= OUTDOOR_NEAR_M -> STAGE_NEAR
                distance <= OUTDOOR_FAR_M -> STAGE_FAR
                else -> STAGE_NONE
            }

            if (stage == STAGE_NONE) return
            if (stage <= reached) {
                // Nothing new to say about this maneuver yet; the reassurance line below
                // is what keeps the walk from falling silent.
                return
            }
            maneuverStage[outdoorStepIndex] = stage

            if (!step.isArrival) {
                val line = when (stage) {
                    STAGE_EXECUTE -> withFacing(step, latitude, longitude)
                    else -> "In ${roundedDistancePhrase(distance)}, ${step.instruction.lowercase()}"
                }
                speakOutdoor(line)
            }

            if (stage < STAGE_EXECUTE) return

            // Executed: move on to the next maneuver.
            maneuverStage.remove(outdoorStepIndex)
            outdoorStepIndex++
        }
    }

    /**
     * Breaks the silence between turns.
     *
     * On a long straight stretch nothing above fires for minutes, and to someone who cannot
     * see the route, silence is indistinguishable from the app having died — the field
     * report is always "it stopped working". Google Maps solves this for sighted users with
     * a visible blue line; without sight it has to be said out loud.
     */
    private fun speakOutdoorReassurance(latitude: Double, longitude: Double) {
        if (!DrishyaState.isNavigating) return
        val steps = outdoorSteps ?: return
        val step = steps.getOrNull(outdoorStepIndex) ?: return

        val now = System.currentTimeMillis()
        if (now - lastOutdoorSpeechMs < OUTDOOR_REASSURE_INTERVAL_MS) return

        val d = FloatArray(1)
        try {
            Location.distanceBetween(latitude, longitude, step.lat, step.lng, d)
        } catch (e: IllegalArgumentException) {
            return
        }
        // Close to a turn the countdown is already talking; this is only for open road.
        if (d[0] <= OUTDOOR_FAR_M) return

        val facing = outdoorHeading?.current()?.takeIf { it.trustworthy }
            ?.let { ", heading ${OutdoorHeading.compassPoint(it.degrees)}" } ?: ""
        speakOutdoor(
            "Keep going for ${roundedDistancePhrase(d[0])}$facing.",
            SpeechClass.PROGRESS
        )
    }

    private fun speakOutdoor(text: String, klass: SpeechClass = SpeechClass.INSTRUCTION) {
        lastOutdoorSpeechMs = System.currentTimeMillis()
        speakerManager.speak(text, klass)
        DrishyaState.updateInstruction(text)
    }

    /**
     * Distances rounded the way a walker can use them. "In 87 meters" implies a precision
     * GPS does not have and nobody can pace out; "in 90 meters" is the same information
     * without the false accuracy.
     */
    private fun roundedDistancePhrase(metres: Float): String = when {
        metres >= 1000f -> "%.1f kilometers".format(metres / 1000f)
        metres >= 100f -> "${(metres / 10f).roundToInt() * 10} meters"
        metres >= 20f -> "${(metres / 5f).roundToInt() * 5} meters"
        else -> "${metres.roundToInt()} meters"
    }

    /**
     * Appends which side the turn is on, when the heading is good enough to say so.
     * Deliberately silent when it is not: naming the wrong side is worse than naming none.
     */
    private fun withFacing(
        step: OutdoorRouteProvider.OutdoorStep,
        latitude: Double,
        longitude: Double
    ): String {
        val heading = outdoorHeading ?: return step.instruction
        val next = outdoorSteps?.getOrNull(outdoorStepIndex + 1) ?: return step.instruction
        val bearing = OutdoorHeading.bearingBetween(latitude, longitude, next.lat, next.lng)
        val side = heading.turnTowards(bearing) ?: return step.instruction
        return "${step.instruction}. It's $side."
    }

    private fun clearOutdoorRoute() {
        outdoorSteps = null
        outdoorPath = emptyList()
        outdoorStepIndex = 0
        maneuverStage.clear()
        DrishyaState.clearOutdoorRoute()
        offRouteFixes = 0
        lastRerouteAtMs = 0L
    }

    /**
     * Detects walking off the planned path and re-plans from where the user actually is.
     *
     * Straight-line distance to the destination cannot catch this: it keeps falling while
     * the user walks confidently down the wrong street, so the app would happily count
     * metres down all the way to a wall. Cross-track distance to the route polyline is what
     * actually notices.
     *
     * A single GPS fix is never trusted — urban multipath routinely throws one 40 m sideways
     * — so it takes [OFF_ROUTE_CONSECUTIVE_FIXES] consecutive bad fixes to trigger, and
     * reroutes are rate-limited so a genuinely lost user isn't buried in re-planning.
     */
    private fun checkOffRoute(latitude: Double, longitude: Double) {
        val path = outdoorPath
        if (path.size < 2 || rerouteInFlight) return

        val deviation = distanceToPathMetres(latitude, longitude, path)
        if (deviation <= OFF_ROUTE_THRESHOLD_M) {
            offRouteFixes = 0
            return
        }

        offRouteFixes++
        if (offRouteFixes < OFF_ROUTE_CONSECUTIVE_FIXES) return

        val now = System.currentTimeMillis()
        if (now - lastRerouteAtMs < REROUTE_COOLDOWN_MS) return

        lastRerouteAtMs = now
        offRouteFixes = 0
        rerouteInFlight = true
        Log.i(TAG, "Off route by ${deviation.roundToInt()} m — recalculating")
        speakerManager.speak("You're off the route. Recalculating.", SpeechClass.INSTRUCTION)
        fetchOutdoorRoute()
    }

    /**
     * Refreshes the remaining distance and arrival estimate from where the user actually is.
     * The ETA is scaled by how much of the route is left rather than recomputed, so it keeps
     * the routing service's own view of walking pace for this particular path.
     */
    private fun updateRouteProgress(latitude: Double, longitude: Double) {
        val remaining = remainingAlongRoute(latitude, longitude) ?: return
        val eta = if (routeTotalM > 0f) {
            (routeTotalSeconds * (remaining / routeTotalM)).roundToInt().coerceAtLeast(0)
        } else 0
        DrishyaState.updateOutdoorProgress(remaining, eta)
    }

    /** Shortest distance in metres from a point to the route path (any segment). */
    private fun distanceToPathMetres(
        lat: Double,
        lng: Double,
        path: List<OutdoorRouteProvider.RoutePoint>
    ): Float {
        var best = Float.MAX_VALUE
        val out = FloatArray(1)
        for (i in 0 until path.size - 1) {
            val d = distanceToSegmentMetres(lat, lng, path[i], path[i + 1], out)
            if (d < best) best = d
        }
        return best
    }

    /**
     * How much of the route is actually left, measured ALONG the path from where the user
     * is now.
     *
     * The figure shown and spoken used to be the route's total length, captured once when
     * the route was fetched and then never touched — so "1.2 kilometers to go" stayed
     * 1.2 kilometres the whole way there, and asking "how far" after ten minutes of walking
     * gave the same answer as at the front door.
     *
     * This snaps the user onto the nearest point of the polyline and sums what remains from
     * there: the tail of the segment they are on, plus every segment after it. Straight-line
     * distance to the destination would be a different and smaller number, and would tell
     * someone walking a bend that they were nearly there.
     */
    private fun remainingAlongRoute(lat: Double, lng: Double): Float? {
        val path = outdoorPath
        if (path.size < 2) return null

        var bestDistance = Float.MAX_VALUE
        var bestIndex = -1
        var bestT = 0.0

        for (i in 0 until path.size - 1) {
            val t = projectionOnSegment(lat, lng, path[i], path[i + 1])
            val d = distanceToProjection(lat, lng, path[i], path[i + 1], t)
            if (d < bestDistance) {
                bestDistance = d
                bestIndex = i
                bestT = t
            }
        }
        if (bestIndex < 0) return null

        var remaining = segmentLengthMetres(path[bestIndex], path[bestIndex + 1]) * (1.0 - bestT)
        for (i in bestIndex + 1 until path.size - 1) {
            remaining += segmentLengthMetres(path[i], path[i + 1])
        }
        return remaining.toFloat()
    }

    /** Where along [a]→[b] the point projects, clamped to the segment (0 = a, 1 = b). */
    private fun projectionOnSegment(
        lat: Double,
        lng: Double,
        a: OutdoorRouteProvider.RoutePoint,
        b: OutdoorRouteProvider.RoutePoint
    ): Double {
        val lngScale = METRES_PER_DEGREE * kotlin.math.cos(Math.toRadians(lat))
        val px = (lng - a.lng) * lngScale
        val py = (lat - a.lat) * METRES_PER_DEGREE
        val bx = (b.lng - a.lng) * lngScale
        val by = (b.lat - a.lat) * METRES_PER_DEGREE
        val lenSq = bx * bx + by * by
        return if (lenSq <= 0.0) 0.0 else ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
    }

    private fun distanceToProjection(
        lat: Double,
        lng: Double,
        a: OutdoorRouteProvider.RoutePoint,
        b: OutdoorRouteProvider.RoutePoint,
        t: Double
    ): Float {
        val lngScale = METRES_PER_DEGREE * kotlin.math.cos(Math.toRadians(lat))
        val px = (lng - a.lng) * lngScale
        val py = (lat - a.lat) * METRES_PER_DEGREE
        val bx = (b.lng - a.lng) * lngScale
        val by = (b.lat - a.lat) * METRES_PER_DEGREE
        val dx = px - t * bx
        val dy = py - t * by
        return kotlin.math.sqrt(dx * dx + dy * dy).toFloat()
    }

    private fun segmentLengthMetres(
        a: OutdoorRouteProvider.RoutePoint,
        b: OutdoorRouteProvider.RoutePoint
    ): Double {
        val lngScale = METRES_PER_DEGREE * kotlin.math.cos(Math.toRadians(a.lat))
        val dx = (b.lng - a.lng) * lngScale
        val dy = (b.lat - a.lat) * METRES_PER_DEGREE
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /**
     * Point-to-segment distance. Latitude/longitude are projected to a local flat plane
     * first — over a walking route's segment lengths the error is negligible, and it avoids
     * a geodesic solve per segment on every GPS fix.
     */
    private fun distanceToSegmentMetres(
        lat: Double,
        lng: Double,
        a: OutdoorRouteProvider.RoutePoint,
        b: OutdoorRouteProvider.RoutePoint,
        scratch: FloatArray
    ): Float {
        val latScale = 111_320.0
        val lngScale = 111_320.0 * kotlin.math.cos(Math.toRadians(lat))
        val px = (lng - a.lng) * lngScale
        val py = (lat - a.lat) * latScale
        val bx = (b.lng - a.lng) * lngScale
        val by = (b.lat - a.lat) * latScale
        val lenSq = bx * bx + by * by
        val t = if (lenSq <= 0.0) 0.0 else ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
        val dx = px - t * bx
        val dy = py - t * by
        scratch[0] = kotlin.math.sqrt(dx * dx + dy * dy).toFloat()
        return scratch[0]
    }

    /**
     * Called the moment a new goal is activated (via DrishyaState.onGoalActivated) so the
     * route plan is spoken immediately. Previously the first instruction was only produced
     * by the next step or GPS tick — indoors, where GPS rarely ticks, the user stood in
     * silence until they started walking blind.
     */
    fun onGoalActivated() {
        if (!DrishyaState.isNavigating) return
        // Outdoor goals (real coordinates): announce, then try to upgrade from straight-line
        // guidance to real footpath turn-by-turn via the routing server (offline-safe: on
        // any failure outdoorSteps stays null and the GPS distance loop guides as before).
        if (DrishyaState.destinationLatitude != 0.0 || DrishyaState.destinationLongitude != 0.0) {
            speakerManager.speak("Navigating to ${DrishyaState.activeGoal.lowercase()}", SpeechClass.INSTRUCTION)
            traceRecorder?.goal(System.currentTimeMillis(), DrishyaState.activeGoal)
            fetchOutdoorRoute()
            return
        }
        if (DrishyaState.activeGoal == lastKnownIndoorGoal) {
            if (indoorRouter.isLost()) {
                // Re-speaking the goal while lost means "get me there from wherever I am" —
                // force a replan from the current best-guess position instead of reporting
                // progress on a route we no longer trust.
                lastKnownIndoorGoal = null
                handleIndoorNavigation()
                return
            }
            // The user repeated the destination they're already walking to — they're
            // asking "where am I?", so give a progress report instead of replanning.
            speakProgressReport(SpeechClass.INSTRUCTION)
            return
        }
        handleIndoorNavigation()
    }

    /**
     * Speaks the user's current situation: how far is left to the destination and the
     * remaining turns measured from the direction they are facing right now. Used when
     * the user repeats the active goal command and for periodic silence-breaking updates.
     */
    private fun speakProgressReport(klass: SpeechClass = SpeechClass.PROGRESS) {
        val destName = indoorRouter.finalDestinationName()
        val remaining = indoorRouter.remainingDistance()
        if (destName == null || remaining == null) {
            // No active route to report on — fall back to normal guidance handling.
            handleIndoorNavigation()
            return
        }
        val guidance = indoorRouter.getGuidance()
        if (guidance.hasArrived) {
            completeArrival(guidance)
            return
        }
        val meters = remaining.roundToInt().coerceAtLeast(1)
        val unit = if (meters == 1) "meter" else "meters"
        // Current instruction only, plus a one-word hint of the next turn — not the whole
        // route, which is too much to hold in mind while walking.
        val turnHint = indoorRouter.upcomingTurn()?.let { " After that, turn $it." } ?: ""
        speakNav("About $meters $unit remaining to $destName. ${guidance.instructionText}.$turnHint", klass)
        lastIndoorDirections = guidance.instructionText
    }

    /**
     * Called on a fixed timer by the foreground service. Doubles as the router's tick:
     * pending turns confirmed by pivoting in place, turn timeouts, and LOST escalations
     * surface here even when the user is standing still — those bypass the 15-second
     * progress-silence gate; plain progress reports still respect it.
     */
    fun processPeriodicUpdate() {
        if (!DrishyaState.isNavigating) return
        if (DrishyaState.destinationLatitude != 0.0 || DrishyaState.destinationLongitude != 0.0) return
        if (lastKnownIndoorGoal == null) return
        val now = System.currentTimeMillis()
        if (now < emergencySuppressionEndTime) return

        val guidance = indoorRouter.getGuidance()
        if (guidance.hasArrived) {
            completeArrival(guidance)
            return
        }
        if (guidance.urgent) {
            speakUrgent(guidance)
            return
        }

        if (now - lastNavSpeechTimeMs < PROGRESS_UPDATE_INTERVAL_MS) return
        speakProgressReport()
    }

    /** Speaks a navigation announcement and stamps the time for the periodic-update timer. */
    private fun speakNav(text: String, klass: SpeechClass = SpeechClass.INSTRUCTION, onDone: (() -> Unit)? = null) {
        lastNavSpeechTimeMs = System.currentTimeMillis()
        DrishyaState.updateInstruction(text)
        speakerManager.speak(text, klass, onDone)
    }

    /**
     * Speaks an urgent guidance line; when the router just went LOST, chains a hands-free
     * microphone open (beep + listen) AFTER the announcement finishes, so the user can
     * answer "say your destination again" without having to find and tap the screen.
     */
    private fun speakUrgent(guidance: IndoorGuidance) {
        earconPlayer?.attention()
        if (indoorRouter.isLost()) {
            speakNav(guidance.instructionText) { DrishyaState.onVoiceCaptureRequested?.invoke() }
        } else {
            speakNav(guidance.instructionText)
        }
        lastIndoorDirections = guidance.instructionText
    }

    /** Announces arrival and tears the finished route down in one place. */
    private fun completeArrival(guidance: IndoorGuidance) {
        speakNav(guidance.instructionText)
        DrishyaState.setNavigationGoal("NONE")
        lastKnownIndoorGoal = null
        indoorRouter.markArrived()
        onIndoorArrival?.invoke()
    }

    /**
     * Processes step updates from physical sensors and re-evaluates indoor guidance.
     * The step's heading has already been consumed by IndoorRouter.recordStep (called
     * upstream by StepDetector) to decide whether the step advanced the route; this
     * hook only refreshes what should be spoken.
     */
    fun processIndoorStep(relativeHeadingRad: Float = 0f) {
        if (!DrishyaState.isNavigating) return

        if (System.currentTimeMillis() < emergencySuppressionEndTime) {
            return // Suppress step announcements during an emergency warning
        }

        handleIndoorNavigation()
    }

    /**
     * Plans a route on first seeing a new goal, then asks IndoorRouter what to say right now
     * and speaks it — handling arrival, corrections (urgent lines are re-spoken even when
     * the text repeats), and normal turn-by-turn progress. Shared by both step-triggered
     * and GPS-fallback-triggered indoor updates.
     */
    private fun handleIndoorNavigation() {
        val goalToken = DrishyaState.activeGoal
        if (goalToken != lastKnownIndoorGoal) {
            lastKnownIndoorGoal = goalToken
            lastIndoorDirections = null
            traceRecorder?.goal(System.currentTimeMillis(), goalToken)
            // Captured BEFORE setGoal: setGoal marks the session as started.
            val freshSession = indoorRouter.isFreshSession()
            val planned = indoorRouter.setGoal(goalToken)
            onNewIndoorGoalStarted?.invoke(freshSession)
            if (!planned) {
                speakNav("I don't know how to get to ${goalToken.lowercase().replace('_', ' ')}")
                return
            }

            // Announce only the FIRST instruction ("Walk 5 meters forward") — the next
            // one is spoken automatically when the user completes this leg. Reciting the
            // whole route at once is overwhelming for a blind user walking it.
            val destName = indoorRouter.finalDestinationName() ?: goalToken.lowercase()
            val guidance = indoorRouter.getGuidance()
            if (guidance.hasArrived) {
                completeArrival(guidance)
                return
            }
            speakNav("Navigating to $destName. ${guidance.instructionText}.")
            // Mark this line as delivered so the user's first step doesn't repeat it.
            lastIndoorDirections = guidance.instructionText
            return
        }

        val guidance = indoorRouter.getGuidance()

        if (guidance.hasArrived) {
            completeArrival(guidance)
            return
        }

        if (guidance.urgent) {
            // Corrections lead with a short attention tone — it lands ~300ms before the
            // TTS engine produces its first syllable, buying the user reaction time.
            speakUrgent(guidance)
        } else if (guidance.instructionText != lastIndoorDirections) {
            speakNav(guidance.instructionText)
            lastIndoorDirections = guidance.instructionText
        }
    }

    /**
     * Calibrates and snaps the estimated position to an approach point near a known landmark
     * upon reading its sign text in the ML Kit OCR stream, and refines the stride-length
     * estimate from the distance actually covered since the previous fix. A fix that
     * contradicts the planned route triggers an automatic replan inside the router; a fix
     * on the destination itself (accepted only near it, or while LOST) confirms arrival.
     */
    fun processTextUpdate(text: String) {
        if (!DrishyaState.isNavigating) return

        val matchedNode = indoorRouter.findMentionedNode(text) ?: return

        // Reading the FINAL destination's sign from far away must not fake an arrival —
        // but close-in (or while lost) it is the strongest confirmation we can get.
        val isFinalDest = matchedNode.id == indoorRouter.finalDestinationId()
        if (isFinalDest && !indoorRouter.isLost() &&
            (indoorRouter.remainingDistance() ?: Float.MAX_VALUE) > FINAL_SIGN_ACCEPT_DISTANCE_M
        ) {
            return
        }

        // Cooldown check: prevent repeated announcements when camera continuously reads the same sign
        val currentTime = System.currentTimeMillis()
        val lastCalibrationTime = lastOcrCalibrationTimes[matchedNode.id] ?: 0L
        if (currentTime - lastCalibrationTime < OCR_CALIBRATION_COOLDOWN_MS) return
        lastOcrCalibrationTimes[matchedNode.id] = currentTime

        indoorRouter.recalibratePosition(matchedNode.id)
        traceRecorder?.fix(currentTime, matchedNode.id)
        lastIndoorDirections = null // force the next guidance line to be spoken even if unchanged

        // One combined utterance — speaking the recalibration notice and the refreshed
        // instruction separately made the second flush the first mid-sentence.
        val guidance = indoorRouter.getGuidance()
        if (guidance.hasArrived) {
            completeArrival(guidance)
            return
        }
        speakNav("Recalibrated near ${matchedNode.displayName}. ${guidance.instructionText}.")
        lastIndoorDirections = guidance.instructionText
    }

    /**
     * Called by the announcer when it speaks an emergency obstacle alert: routine
     * guidance (distance milestones, step updates, progress reports) stays quiet
     * briefly so the alert lands clearly.
     */
    fun noteEmergencyAnnounced() {
        emergencySuppressionEndTime = System.currentTimeMillis() + 3000L
    }

    /**
     * Resets the navigation session filters.
     */
    fun reset() {
        lastAnnouncedDistance = -1f
        lastIndoorDirections = null
        lastOcrCalibrationTimes.clear()
        lastKnownIndoorGoal = null
        clearOutdoorRoute()
        indoorRouter.resetPosition()
    }
}
