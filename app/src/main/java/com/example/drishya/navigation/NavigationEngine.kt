package com.example.drishya.navigation

import android.content.Context
import android.location.Location
import android.util.Log
import com.example.drishya.core.DrishyaState
import com.example.drishya.core.TraceRecorder
import com.example.drishya.speech.EarconPlayer
import com.example.drishya.speech.SpeakerManager
import com.example.drishya.voice.SpeechPriority
import com.example.drishya.vision.VisionManager
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Handles distance tracking calculations and triggers voice alerts at geofencing milestones
 * to guide the user towards their designated navigation goal (outdoor GPS) or their indoor
 * destination (closed-loop graph routing, see IndoorRouter).
 *
 * Outdoors, [RouteTracker] decides what to say from each GPS fix and [GuidancePhraser]
 * words it; this class only routes those events to the right speech lane. Turn calls
 * ("Turn left now") may cut off commentary but never a hazard warning (see
 * SpeechQueue.mayInterrupt). Obstacle/face announcements live in announce/AnnouncerPolicy,
 * which owns ALL proactive non-guidance speech.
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

    /** Follows the walker along the fetched route; null = no route (crow-flies guidance). */
    @Volatile
    private var tracker: RouteTracker? = null

    /** A route is wanted for the current outdoor goal and hasn't been fetched yet. */
    private var needsRoute = false
    /** The next fetch replaces a route the walker left (spoken differently, rate-limited). */
    private var nextFetchIsReroute = false
    @Volatile
    private var routeRequestInFlight = false
    private var routeFailures = 0
    private var lastRerouteAtMs = 0L

    /** Crow-flies fallback: what was last said and when, so it speaks on progress, not per fix. */
    private var lastCrowFliesM = -1.0
    private var lastCrowFliesAtMs = 0L

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Fired when an indoor route completes, so a waiting street leg can announce itself. */
    @Volatile
    var onIndoorArrival: (() -> Unit)? = null

    /** Absolute facing, so the start of a route can be described as left/right/ahead.
     * Set by the service while outdoors; null indoors. */
    @Volatile
    var outdoorHeading: OutdoorHeading? = null

    /**
     * How long before the SAME indoor correction may be spoken again.
     *
     * Advice that CHANGES is never held back — a different turn is new information and the
     * entire point of a correction. Only the identical sentence waits, which is what turned
     * going the wrong way into an unbroken wall of speech: corrections are evaluated on every
     * footstep, so an unchanging one was re-read roughly twice a second.
     */
    private val URGENT_REPEAT_MS = 8_000L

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

    /**
     * How much closer the destination must be before the same route is read out again.
     * Below this the user has not meaningfully moved, and repeating the distance is a
     * countdown rather than guidance.
     */
    private val PROGRESS_REPORT_MIN_DELTA_M = 2.0f

    /** Remaining distance at the last spoken progress report, for the gate above. */
    private var lastReportedRemainingM: Float? = null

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
     * Processes one GPS fix.
     *
     * Outdoors with a fetched route, [RouteTracker] decides what the walker needs to hear and
     * [GuidancePhraser] words it. Without a route (offline, routing failed) the honest
     * fallback is where the destination lies as the crow flies. A goal without coordinates
     * is a room on the indoor graph and goes to the indoor router.
     */
    fun processLocationUpdate(
        latitude: Double,
        longitude: Double,
        accuracyM: Float = DEFAULT_ACCURACY_M,
        timeMs: Long = System.currentTimeMillis()
    ) {
        if (!DrishyaState.isNavigating) {
            lastCrowFliesM = -1.0
            return
        }

        // Which engine guides is decided by the DESTINATION, not by where the user is: a
        // goal with real coordinates is a street address and needs GPS, one without is a
        // room on the indoor graph. The environment decides the handoff (see
        // JourneyCoordinator); it must not also override the route already running, or a
        // patchy fix inside a doorway would silently swap engines mid-instruction.
        val destLat = DrishyaState.destinationLatitude
        val destLng = DrishyaState.destinationLongitude
        if (latitude == 0.0 || longitude == 0.0 || (destLat == 0.0 && destLng == 0.0)) {
            if (System.currentTimeMillis() < emergencySuppressionEndTime) return
            handleIndoorNavigation()
            return
        }

        // A route that could not be fetched yet (no fix when the goal was set, offline, or
        // a reroute waiting out its cooldown) is retried from here, on real movement.
        tryFetchRoute()

        val t = tracker
        if (t == null) {
            if (!routeRequestInFlight) crowFliesGuidance(latitude, longitude)
            return
        }

        // Every fix goes to the tracker, even during a hazard warning — skipping fixes is
        // how turns used to be missed. What it says queues behind the warning instead
        // (SpeechQueue.mayInterrupt never lets a turn cut off a hazard).
        val events = t.update(RouteTracker.Fix(latitude, longitude, accuracyM, timeMs))
        publishProgress(t)
        for (event in events) deliver(event)
    }

    /** Speaks one guidance event on the lane its urgency calls for, then acts on it. */
    private fun deliver(event: GuidanceEvent) {
        val text = GuidancePhraser.say(event, destinationName())
        when (event) {
            // Due right now: may cut off commentary (never a hazard), and is worthless late.
            is GuidanceEvent.Execute, GuidanceEvent.WrongDirection ->
                speakerManager.interruptAndSpeak(text, SpeechPriority.NAVIGATION, ttlMs = EXECUTE_TTL_MS)
            // Reassurance is the one cue that may simply be dropped if something else talks.
            is GuidanceEvent.OnTrack ->
                speakerManager.queueSpeech(
                    text, SpeechPriority.NAVIGATION, ttlMs = REASSURE_TTL_MS, dedupeKey = "nav-on-track"
                )
            else -> speakerManager.speak(text, SpeechPriority.NAVIGATION)
        }
        DrishyaState.updateInstruction(text)
        lastNavSpeechTimeMs = System.currentTimeMillis()

        when (event) {
            is GuidanceEvent.Arrived -> finishOutdoorJourney()
            is GuidanceEvent.OffRoute -> {
                needsRoute = true
                nextFetchIsReroute = true
                tryFetchRoute()
            }
            else -> Unit
        }
    }

    /**
     * Fetches a route if one is wanted and nothing stops it. Reroutes are rate-limited so a
     * footpath the map data doesn't know can't produce "finding a new route" every few
     * seconds; a blocked reroute stays wanted and goes out once the cooldown passes.
     */
    private fun tryFetchRoute() {
        if (!needsRoute || routeRequestInFlight || !DrishyaState.isNavigating) return
        val fromLat = DrishyaState.currentLatitude
        val fromLng = DrishyaState.currentLongitude
        if (fromLat == 0.0 && fromLng == 0.0) return // no fix yet; retried on the first one

        val now = System.currentTimeMillis()
        val isReroute = nextFetchIsReroute
        if (isReroute && now - lastRerouteAtMs < REROUTE_COOLDOWN_MS) return
        if (isReroute) lastRerouteAtMs = now

        needsRoute = false
        routeRequestInFlight = true
        val goal = DrishyaState.activeGoal
        val destination = Geo.LatLng(DrishyaState.destinationLatitude, DrishyaState.destinationLongitude)
        outdoorRouteProvider.fetchWalkingRoute(Geo.LatLng(fromLat, fromLng), destination) { route ->
            // Network callback thread → main, where every other piece of guidance state lives.
            mainHandler.post { onRouteFetched(route, goal, isReroute) }
        }
    }

    private fun onRouteFetched(route: WalkingRoute?, goal: String, isReroute: Boolean) {
        routeRequestInFlight = false
        // The user may have cancelled or switched goals while the request ran.
        if (!DrishyaState.isNavigating || DrishyaState.activeGoal != goal) return

        if (route == null || route.path.size < 2) {
            routeFailures++
            tracker = null
            lastCrowFliesM = -1.0 // speak the straight-line direction on the next fix
            if (routeFailures == 1) {
                speakerManager.speak(
                    "I couldn't get walking directions. I'll point you toward ${destinationName()} instead.",
                    SpeechPriority.NAVIGATION
                )
            }
            // Keep trying in the background — connectivity on a street comes and goes —
            // with the reroute cooldown as the back-off.
            needsRoute = true
            nextFetchIsReroute = true
            lastRerouteAtMs = System.currentTimeMillis()
            return
        }

        val t = RouteTracker(route)
        tracker = t
        routeFailures = 0
        val total = route.totalDistanceM.takeIf { it > 0.0 } ?: RouteGeometry(route.path).lengthM
        DrishyaState.updateOutdoorRoute(
            path = route.path.map { it.lat to it.lng },
            remainingM = total.toFloat(),
            etaSeconds = route.durationSeconds,
            destination = DrishyaState.activeGoal,
            destinationAt = route.destination.lat to route.destination.lng
        )
        publishProgress(t)

        // ── Setting off ──
        // The hardest moment of the walk: the user is standing still, so there is no GPS
        // course to orient them. The compass (when trustworthy) turns "head north" into
        // "turn to your right"; without it, they start walking and the tracker says within
        // a few fixes if it's the wrong way.
        val facing = outdoorHeading?.current()?.takeIf { it.trustworthy }?.degrees?.toDouble()
        val text = GuidancePhraser.departure(
            destinationName = destinationName(),
            totalM = total,
            durationS = route.durationSeconds,
            routeBearingDeg = RouteGeometry(route.path).bearingAt(DEPARTURE_BEARING_AT_M),
            facingDeg = facing,
            street = route.maneuvers.firstOrNull()?.street,
            firstTurnM = t.progress.distanceToNextM,
            summary = !isReroute
        )
        speakerManager.speak(text, SpeechPriority.NAVIGATION)
        DrishyaState.updateInstruction(text)
        lastNavSpeechTimeMs = System.currentTimeMillis()
    }

    /** Mirrors the tracker's view for the map screen and for "how far" / "next turn". */
    private fun publishProgress(t: RouteTracker) {
        val p = t.progress
        DrishyaState.updateOutdoorProgress(p.remainingM.toFloat(), p.etaSeconds, p.alongM.toFloat())
        val next = p.nextManeuver
        if (next != null) {
            DrishyaState.updateNextManeuver(
                GuidancePhraser.maneuverPhrase(next),
                (p.distanceToNextM ?: 0.0).toFloat(),
                next.type.name
            )
        } else {
            DrishyaState.updateNextManeuver("", 0f)
        }
    }

    /**
     * No route: say where the destination is, relative to the walker, as they make progress
     * toward it — every 50 m closer or every 90 s, not on every fix.
     */
    private fun crowFliesGuidance(latitude: Double, longitude: Double) {
        val here = Geo.LatLng(latitude, longitude)
        val dest = Geo.LatLng(DrishyaState.destinationLatitude, DrishyaState.destinationLongitude)
        val distance = Geo.distanceM(here, dest)

        if (distance <= CROW_ARRIVE_M) {
            speakerManager.speak(GuidancePhraser.say(GuidanceEvent.Arrived(null), destinationName()), SpeechPriority.NAVIGATION)
            finishOutdoorJourney()
            return
        }

        val now = System.currentTimeMillis()
        val due = lastCrowFliesM < 0 ||
            lastCrowFliesM - distance >= CROW_STEP_M ||
            now - lastCrowFliesAtMs >= CROW_INTERVAL_MS
        if (!due) return
        lastCrowFliesM = distance
        lastCrowFliesAtMs = now

        val facing = outdoorHeading?.current()?.takeIf { it.trustworthy }?.degrees
        val relative = facing?.let {
            OutdoorHeading.relativeAngle(it, Geo.bearingDeg(here, dest).toFloat()).toDouble()
        }
        val text = GuidancePhraser.crowFlies(destinationName(), distance, relative)
        speakerManager.queueSpeech(text, SpeechPriority.NAVIGATION, dedupeKey = "nav-crow-flies")
        DrishyaState.updateInstruction(text)
    }

    private fun finishOutdoorJourney() {
        DrishyaState.setNavigationGoal("NONE")
        clearOutdoorRoute()
        lastRerouteAtMs = 0L // journey over; the next one starts with a clean cooldown
        indoorRouter.resetPosition()
    }

    private fun clearOutdoorRoute() {
        tracker = null
        needsRoute = false
        nextFetchIsReroute = false
        routeFailures = 0
        lastCrowFliesM = -1.0
        DrishyaState.clearOutdoorRoute()
        // NOT lastRerouteAtMs: it is cleared only where a genuinely NEW journey starts
        // (reset and arrival), so a reroute can never wipe its own cooldown.
    }

    /** The destination as it should be spoken ("apollo pharmacy", not "APOLLO_PHARMACY"). */
    private fun destinationName(): String =
        DrishyaState.activeGoal.replace('_', ' ').lowercase().ifBlank { "your destination" }

    /**
     * Called the moment a new goal is activated (via DrishyaState.onGoalActivated) so the
     * route plan is spoken immediately. Previously the first instruction was only produced
     * by the next step or GPS tick — indoors, where GPS rarely ticks, the user stood in
     * silence until they started walking blind.
     */
    fun onGoalActivated() {
        if (!DrishyaState.isNavigating) return
        // Outdoor goals (real coordinates): fetch a walking route and hand it to the
        // RouteTracker. Offline-safe: if no route comes back, crow-flies guidance runs and
        // the fetch keeps retrying in the background.
        if (DrishyaState.destinationLatitude != 0.0 || DrishyaState.destinationLongitude != 0.0) {
            speakerManager.speak("Finding a walking route to ${destinationName()}.", SpeechPriority.NAVIGATION)
            traceRecorder?.goal(System.currentTimeMillis(), DrishyaState.activeGoal)
            clearOutdoorRoute()
            needsRoute = true
            nextFetchIsReroute = false
            tryFetchRoute()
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
            speakProgressReport(SpeechPriority.NAVIGATION)
            return
        }
        handleIndoorNavigation()
    }

    /**
     * Speaks the user's current situation: how far is left to the destination and the
     * remaining turns measured from the direction they are facing right now. Used when
     * the user repeats the active goal command and for periodic silence-breaking updates.
     */
    private fun speakProgressReport(klass: SpeechPriority = SpeechPriority.AMBIENT) {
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

        // ── A distance is not sayable when we have lost the user ──
        //
        // This used to prefix EVERY report with "about 9 meters remaining to washroom",
        // including when the guidance behind it was "Stop. You may have gone the wrong way,
        // and I have lost track of where you are." Those two sentences contradict each
        // other: the remaining distance is computed from a position the very next clause
        // admits is unknown. Stating it anyway is worse than saying nothing, because a
        // blind user has no second source to check it against.
        if (guidance.urgent) {
            speakUrgent(guidance)
            return
        }

        // ── A progress report needs PROGRESS ──
        //
        // This fired on the timer alone, so it re-read the route every 15 s whether or not
        // the user had covered any ground — "three metres remaining", "two metres",
        // "one metre" to somebody standing still. Repeating a distance the user has not
        // travelled is not guidance, it is a countdown they cannot act on, and it teaches
        // them to stop listening.
        //
        // Anything genuinely new still speaks regardless of this gate: arrival, urgent
        // corrections and turn instructions all return before reaching here.
        val previous = lastReportedRemainingM
        if (previous != null && abs(previous - remaining) < PROGRESS_REPORT_MIN_DELTA_M &&
            guidance.instructionText == lastIndoorDirections
        ) {
            return
        }
        lastReportedRemainingM = remaining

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
    private fun speakNav(text: String, klass: SpeechPriority = SpeechPriority.NAVIGATION, onDone: (() -> Unit)? = null) {
        lastNavSpeechTimeMs = System.currentTimeMillis()
        DrishyaState.updateInstruction(text)
        speakerManager.speak(text, klass, onDone = onDone)
    }

    /**
     * Speaks an urgent guidance line; when the router just went LOST, chains a hands-free
     * microphone open (beep + listen) AFTER the announcement finishes, so the user can
     * answer "say your destination again" without having to find and tap the screen.
     */
    /** Holds back identical corrections; see RepeatGate for why only identical ones. */
    private val urgentGate = com.example.drishya.voice.RepeatGate(URGENT_REPEAT_MS)

    /** True once the mic has been offered for the CURRENT lost episode. */
    private var offeredMicWhileLost = false

    /**
     * Speaks a correction — at most once per [URGENT_REPEAT_MS] for the same advice.
     *
     * This had no rate limit at all, and [handleIndoorNavigation] runs on EVERY FOOTSTEP.
     * Someone who had gone the wrong way therefore heard the entire correction re-read twice
     * a second, which is what was reported: a wall of speech that never stops. Worse, while
     * lost it re-opened the microphone after every repetition, so each new correction
     * superseded the session the last one had just started — the user could not get a word
     * in, which is the exact moment they most need to.
     *
     * Advice that CHANGES is spoken immediately: a different turn is new information and the
     * whole point of a correction. Only the identical sentence is held back.
     */
    private fun speakUrgent(guidance: IndoorGuidance) {
        if (!urgentGate.allow(guidance.instructionText)) return

        earconPlayer?.attention()
        if (indoorRouter.isLost() && !offeredMicWhileLost) {
            // Offer the mic ONCE per episode, not after every correction.
            offeredMicWhileLost = true
            speakNav(guidance.instructionText) { DrishyaState.onVoiceCaptureRequested?.invoke() }
        } else {
            speakNav(guidance.instructionText)
        }
        lastIndoorDirections = guidance.instructionText
    }

    /** Back on track: the next thing to go wrong deserves an immediate correction. */
    private fun clearUrgentState() {
        urgentGate.reset()
        offeredMicWhileLost = false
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
        } else {
            // Back on the route: a later correction should land straight away rather than
            // being held back by the cooldown from this one.
            clearUrgentState()
            // Only lines worth saying: a leg's opening, and its countdown milestones. The
            // in-between countdown ("4 meters… 3 meters…") stays on screen and in "how far".
            if (guidance.instructionText != lastIndoorDirections && guidance.worthSpeaking) {
                speakNav(guidance.instructionText)
                lastIndoorDirections = guidance.instructionText
            } else if (guidance.instructionText != lastIndoorDirections) {
                DrishyaState.updateInstruction(guidance.instructionText)
            }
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
        lastIndoorDirections = null
        lastOcrCalibrationTimes.clear()
        lastKnownIndoorGoal = null
        clearOutdoorRoute()
        lastRerouteAtMs = 0L
        indoorRouter.resetPosition()
    }

    private companion object {
        /** Used when a fix carries no accuracy figure. */
        const val DEFAULT_ACCURACY_M = 15f

        /** "Turn left now" said 6 s late is wrong, not cautious: drop it instead. */
        const val EXECUTE_TTL_MS = 6_000L
        const val REASSURE_TTL_MS = 5_000L

        /** Minimum gap between reroutes (and between retries of a failed fetch). */
        const val REROUTE_COOLDOWN_MS = 20_000L

        /** Crow-flies fallback: speak every 50 m of progress or every 90 s. */
        const val CROW_STEP_M = 50.0
        const val CROW_INTERVAL_MS = 90_000L
        const val CROW_ARRIVE_M = 15.0

        /** Measure the route's starting direction a few metres in, past any kink at the pin. */
        const val DEPARTURE_BEARING_AT_M = 10.0
    }
}
