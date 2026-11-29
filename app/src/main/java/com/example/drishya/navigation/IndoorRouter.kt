package com.example.drishya.navigation

import android.content.Context
import android.util.Log
import com.example.drishya.core.DrishyaState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.sqrt

/** Result of asking the router "what should I tell the user right now." */
data class IndoorGuidance(
    val instructionText: String,
    val hasArrived: Boolean = false,
    /** Corrective/critical line that must be spoken immediately, even if the same
     * text was already spoken before (the caller normally suppresses repeats). */
    val urgent: Boolean = false,
    /**
     * Whether this line deserves to be SAID, as opposed to shown and kept current for "how
     * far". A leg's opening line always is; its metre-by-metre countdown only at milestones
     * (see [IndoorRouter.countdownWorthSpeaking]).
     */
    val worthSpeaking: Boolean = true
)

/**
 * Graph-based indoor navigation engine with CLOSED-LOOP guidance.
 *
 * Routes are computed with A* over the node/edge graph loaded from assets/indoor_map.json.
 * Unlike the earlier open-loop design (which advanced position on faith with every step),
 * this router never assumes an instruction was followed:
 *
 *  - A step only advances position along the route when the user's fused heading roughly
 *    matches the current leg's bearing (±[OFF_ROUTE_TOLERANCE_RAD]).
 *  - Every announced turn enters TURN_PENDING: position freezes until the heading actually
 *    changes to the new leg's bearing. Turning the wrong way triggers an immediate
 *    correction; never turning triggers one re-prompt, then LOST.
 *  - A scalar position uncertainty σ (meters) grows as the user walks — slowly when steps
 *    agree with the route, quickly when they don't — and is reset by OCR landmark fixes.
 *    Crossing [LOST_SIGMA_M] on disagreeing steps enters LOST instead of guessing.
 *  - An OCR fix that contradicts the planned route (or arrives while LOST) triggers an
 *    automatic replan from the recognized landmark to the same goal.
 *
 * Heading frame: all headings are relative to the baseline captured when the FIRST goal of
 * a session is set (user assumed to face map +Y at that moment). The baseline persists
 * across chained goals so map bearings stay comparable; gyro drift over very long sessions
 * is absorbed by the wide tolerance bands and OCR fixes.
 *
 * All coordinates are in meters relative to LOBBY (0, 0).
 */
class IndoorRouter(val map: IndoorMap) {

    constructor(context: Context) : this(IndoorMap(context))

    private val TAG = "IndoorRouter"

    private enum class NavPhase { GUIDING, TURN_PENDING, LOST }

    /** Injectable time source so JVM tests can drive turn timeouts without sleeping. */
    var clock: () -> Long = { System.currentTimeMillis() }

    @Volatile
    var currentX: Float = 0.0f
        private set

    @Volatile
    var currentY: Float = 0.0f
        private set

    // ── Shadow dead reckoning ──
    // The OFFICIAL position only advances along the planned route (immune to compass
    // noise). But wrong-direction steps still move the user somewhere real — the shadow
    // estimate tracks them by raw heading, so a LOST replan can start from where the
    // user actually wandered to instead of where they left the route (which made the
    // recovered route's distances wrong by the length of the detour).
    private var shadowX = 0.0f
    private var shadowY = 0.0f

    private var currentPath: List<IndoorNode> = emptyList()
    private var pathIndex: Int = 0
    private var activeGoalToken: String? = null

    /** Supplies the live fused heading (radians, session-relative) between steps, so a
     * pending turn can be confirmed while the user pivots in place without stepping.
     * Wired to StepDetector by the foreground service. */
    @Volatile
    var headingProvider: (() -> Float)? = null

    /** Fired with a freshly measured stride length (meters/step) whenever an OCR
     * calibration fix provides enough data to estimate it. See StepDetector. */
    var onStrideCalibrated: ((Float) -> Unit)? = null

    private var stepsSinceCalibration = 0

    /**
     * The last position known to be TRUE — the session anchor, or wherever the most recent
     * OCR landmark fix put the user. Stride calibration measures from here.
     *
     * Without it the calibration measured the wrong quantity entirely: it used the gap
     * between the ESTIMATE and the landmark, which is the estimate's ERROR, and divided
     * that by the steps walked. Those are unrelated numbers. A user who walked 5 m in 4
     * steps while the estimate advanced 2 m was reported as 0.75 m/step instead of 1.25,
     * and a PERFECT estimate — zero error — measured as a zero-length walk and was thrown
     * away. Since the result is smoothed back into StepDetector, that dragged the stride
     * estimate down over a session and with it every distance the app announces.
     */
    private var lastFixX = 0.0f
    private var lastFixY = 0.0f
    private val MIN_STEPS_FOR_CALIBRATION = 3
    private val MIN_CALIBRATION_DISTANCE_M = 1.0f
    private val MIN_STRIDE_M = 0.4f
    private val MAX_STRIDE_M = 1.1f

    // Anti-chatter: only announce a shorter distance, never a longer one (absorbs PDR wobble).
    private var lastAnnouncedDistInt = -1

    // ── Closed-loop state ──
    private var phase = NavPhase.GUIDING

    // The session-relative bearing the user must face to walk the current leg. Set from
    // route geometry at each leg entry; comparable to StepDetector headings because both
    // share the goal-start baseline (user faces map +Y when the first goal is spoken).
    private var expectedHeadingRad = 0f

    private var turnPendingSinceMs = 0L
    private var turnReprompted = false
    private var unconfirmedTurnSteps = 0
    private var offRouteSteps = 0
    private var lastCorrectionMs = 0L

    // One-shot corrective line produced by recordStep / phase changes, consumed (and
    // spoken as urgent) by the next getGuidance call.
    private var pendingUrgentText: String? = null

    /** Position uncertainty in meters. Grows while walking, shrinks only on real fixes. */
    @Volatile
    var sigmaM: Float = SIGMA_INITIAL_M
        private set

    // facingBearing = the map bearing the user is assumed to face right now (the direction
    // of the leg they're currently walking). Turns are announced as the change from this to
    // the next leg's bearing. For a session's first goal this is 0 (map +Y); for chained
    // goals it is the user's live heading at goal time, so the first turn instruction is
    // physically correct from wherever they actually stand facing.
    private var facingBearing = 0f
    private var legJustEntered = true
    private var hasEverRouted = false

    // The instruction currently in force for this leg and the distance it was built at, so a
    // just-announced turn ("Turn left. 3 meters to Washroom") isn't instantly overwritten by
    // a forward-countdown line at the same distance.
    private var legInstruction = "Walk forward"
    /** Whether [legInstruction] is a line to speak (leg opening or countdown milestone). */
    private var legInstructionSpoken = true
    /** The countdown distance last seen on this leg, to detect crossing a milestone. */
    private var lastCountdownDist = -1
    private var legEntryDistInt = -1

    private val ARRIVAL_RADIUS_M = 1.0f

    // Transition radius for INTERMEDIATE waypoints (see the advance loop for why this is
    // deliberately tighter than the destination's arrival radius).
    private val WAYPOINT_RADIUS_M = 0.5f

    // Segments whose bearings differ by less than this are treated as one straight run,
    // so distances announced to the user span pass-through junctions ("walk 5 meters
    // forward") instead of stopping at each invisible corridor node.
    private val COLLINEAR_TOLERANCE_RAD = Math.toRadians(20.0).toFloat()

    // ─────────────────────────────────────────────────────────────────────────
    // Position Tracking
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Processes one verified stride. CLOSED LOOP: the position estimate only advances along
     * the route when [relativeHeadingRad] (captured at the step) roughly matches the current
     * leg's bearing. Steps taken while a turn is unconfirmed or while pointing off-route
     * never advance the estimate — they grow σ and, when sustained, produce corrective
     * speech or a LOST transition.
     */
    @Synchronized
    fun recordStep(strideLength: Float, relativeHeadingRad: Float = 0f) {
        if (currentPath.isEmpty() || pathIndex >= currentPath.size) return
        val now = clock()

        when (phase) {
            NavPhase.LOST -> {
                // The official estimate is untrusted and frozen — but keep shadow-tracking
                // the wanderer so the recovery replan starts from where they really are.
                advanceShadow(strideLength, relativeHeadingRad)
                return
            }

            NavPhase.TURN_PENDING -> {
                val err = normalizeAngle(relativeHeadingRad - expectedHeadingRad)
                if (abs(err) <= TURN_CONFIRM_TOLERANCE_RAD) {
                    confirmTurn()
                    // The confirming step is the tail of the physical pivot, NOT forward
                    // progress — advancing on it moved the estimate a phantom stride past
                    // the corner (felt in the field as position "teleporting" toward the
                    // destination right after every turn). Progress resumes next step.
                    sigmaM += strideLength * SIGMA_GROWTH_ALIGNED
                } else {
                    unconfirmedTurnSteps++
                    advanceShadow(strideLength, relativeHeadingRad)
                    sigmaM += strideLength * SIGMA_GROWTH_UNCONFIRMED
                    Log.i(TAG, "Step during unconfirmed turn (err=%.2f rad) — not advancing".format(err))
                    // ANY sustained walking without the required turn gets corrected:
                    // >120° off means they turned the wrong way; anything else means they
                    // walked straight past the corner ("Stop. Turn left now.") — the
                    // previous wrong-way-only check left exactly that case silent.
                    //
                    // REACTION GRACE: the spoken turn instruction itself takes ~2.5s, and a
                    // walker covers 2-3 steps while hearing + processing it. Corrections
                    // that fire inside that window scold the user for not obeying words
                    // still being spoken (field-reported as the app feeling "sensitive"),
                    // and being urgent they even cut the instruction off mid-sentence.
                    if (unconfirmedTurnSteps >= MISSED_TURN_STEP_LIMIT &&
                        now - turnPendingSinceMs > TURN_REACTION_GRACE_MS &&
                        now - lastCorrectionMs > CORRECTION_COOLDOWN_MS
                    ) {
                        lastCorrectionMs = now
                        // Same sentence whether they turned the wrong way or missed the
                        // turn entirely: they are going wrong, here is the way from here.
                        pendingUrgentText = wrongDirectionInstruction(err)
                    }
                    if (sigmaM > LOST_SIGMA_M) enterLost()
                }
            }

            NavPhase.GUIDING -> {
                val err = normalizeAngle(relativeHeadingRad - expectedHeadingRad)
                if (abs(err) <= OFF_ROUTE_TOLERANCE_RAD) {
                    offRouteSteps = 0
                    advanceAlongRoute(strideLength)
                    sigmaM += strideLength * SIGMA_GROWTH_ALIGNED
                } else {
                    offRouteSteps++
                    advanceShadow(strideLength, relativeHeadingRad)
                    sigmaM += strideLength * SIGMA_GROWTH_MISALIGNED
                    Log.i(TAG, "Off-route step %d (err=%.2f rad) — not advancing".format(offRouteSteps, err))
                    if (offRouteSteps >= OFF_ROUTE_STEP_LIMIT &&
                        now - lastCorrectionMs > CORRECTION_COOLDOWN_MS
                    ) {
                        lastCorrectionMs = now
                        offRouteSteps = 0
                        pendingUrgentText = wrongDirectionInstruction(err)
                    }
                    if (sigmaM > LOST_SIGMA_M) enterLost()
                }
            }
        }
    }

    /** Moves the estimate one stride toward the next waypoint, clamped so it never overshoots. */
    private fun advanceAlongRoute(strideLength: Float) {
        val target = currentPath[pathIndex]
        val dx = target.x - currentX
        val dy = target.y - currentY
        val dist = sqrt(dx * dx + dy * dy)
        if (dist > 0.001f) {
            val move = minOf(strideLength, dist)
            currentX += move * dx / dist
            currentY += move * dy / dist
            stepsSinceCalibration++
            DrishyaState.updateIndoorPosition(currentX, currentY)
        }
        // On-route walking re-syncs the shadow: it only diverges while off-heading.
        shadowX = currentX
        shadowY = currentY
        Log.i(TAG, "Step along route → pos=(%.2f, %.2f) σ=%.1fm toward ${target.id}".format(currentX, currentY, sigmaM))
    }

    /** Raw dead reckoning of an off-route step: one stride along the ACTUAL heading. */
    private fun advanceShadow(strideLength: Float, headingRad: Float) {
        shadowX += strideLength * kotlin.math.sin(headingRad)
        shadowY += strideLength * kotlin.math.cos(headingRad)
    }

    private fun confirmTurn() {
        phase = NavPhase.GUIDING
        unconfirmedTurnSteps = 0
        offRouteSteps = 0
        Log.i(TAG, "Turn confirmed by heading — resuming progress")
    }

    private fun enterLost() {
        if (phase == NavPhase.LOST) return
        phase = NavPhase.LOST
        pendingUrgentText = LOST_INSTRUCTION
        Log.w(TAG, "Entered LOST (σ=%.1fm) — awaiting OCR fix or new goal".format(sigmaM))
    }

    /** True while the router has given up on its position estimate. */
    @Synchronized
    fun isLost(): Boolean = phase == NavPhase.LOST

    /** True until the first goal of this session is planned (used to decide whether the
     * heading baseline should be re-anchored to the user's current facing). */
    @Synchronized
    fun isFreshSession(): Boolean = !hasEverRouted

    /**
     * The ONE correction sentence, used for every way of going wrong — drifting off the
     * line, walking past a turn, or heading backwards. Field feedback: the old wording
     * varied per case ("You are veering off course…", "Other way…", "Stop. Turn left
     * now…") and buried the useful part. A walker who is already going wrong needs exactly
     * two facts: that they are wrong, and where to go from where they now stand.
     *
     * Shape: "Wrong way. Turn left, then walk 3 meters."
     */
    private fun wrongDirectionInstruction(err: Float): String {
        val turn = describeTurn(normalizeAngle(-err))
        val walk = walkPhrase()
        val turnPart = if (turn == "straight") "Keep going straight" else "Turn $turn"
        return if (walk.isEmpty()) "Wrong way. $turnPart." else "Wrong way. $turnPart, then $walk."
    }

    /**
     * "walk N meters" — how far to go once the direction is fixed, measured to the end of
     * the current collinear run (the same span leg announcements use). Field report: after
     * a correction the app said nothing about distance until the next progress tick,
     * leaving the user walking blind.
     */
    private fun walkPhrase(): String {
        if (currentPath.isEmpty() || pathIndex >= currentPath.size) return ""
        val prev = currentPath.getOrNull(pathIndex - 1)
        val target = currentPath[pathIndex]
        var runBearing = if (prev != null) {
            atan2(target.x - prev.x, target.y - prev.y)
        } else {
            atan2(target.x - currentX, target.y - currentY)
        }
        var dist = distanceTo(target)
        var i = pathIndex
        while (i + 1 < currentPath.size) {
            val a = currentPath[i]
            val b = currentPath[i + 1]
            val segBearing = atan2(b.x - a.x, b.y - a.y)
            if (abs(normalizeAngle(segBearing - runBearing)) > COLLINEAR_TOLERANCE_RAD) break
            val sdx = b.x - a.x
            val sdy = b.y - a.y
            dist += sqrt(sdx * sdx + sdy * sdy)
            runBearing = segBearing
            i++
        }
        val distInt = ceil(dist).toInt().coerceAtLeast(1)
        val unit = if (distInt == 1) "meter" else "meters"
        return "walk $distInt $unit"
    }

    /**
     * Snaps the user's estimated position to an approach point near a visually-confirmed
     * landmark (OCR calibration) and, if enough steps were walked since the last fix, reports
     * a freshly measured stride length via [onStrideCalibrated]. This is the σ reset point.
     *
     * If the fix contradicts the planned route — the landmark is not on the remaining path,
     * or the router is LOST — the route is automatically replanned from the landmark to the
     * active goal (silent wrong-turn recovery).
     */
    @Synchronized
    fun recalibratePosition(nodeId: String) {
        val node = map.nodes[nodeId] ?: return
        val (ax, ay) = if (node.hidden) node.x to node.y else map.approachPoint(nodeId)

        if (stepsSinceCalibration >= MIN_STEPS_FOR_CALIBRATION) {
            // Measure between two positions known to be TRUE — the previous fix and this
            // one — because that span is what the user's legs actually covered. Straight
            // line, so a route that curved between the two reads slightly short; that is
            // the conservative direction, and the clamp below rejects anything absurd.
            val dx = ax - lastFixX
            val dy = ay - lastFixY
            val walkedDistance = sqrt(dx * dx + dy * dy)
            if (walkedDistance >= MIN_CALIBRATION_DISTANCE_M) {
                val impliedStride = walkedDistance / stepsSinceCalibration
                if (impliedStride in MIN_STRIDE_M..MAX_STRIDE_M) {
                    onStrideCalibrated?.invoke(impliedStride)
                }
            }
        }
        stepsSinceCalibration = 0
        lastFixX = ax
        lastFixY = ay

        currentX = ax
        currentY = ay
        shadowX = ax
        shadowY = ay
        sigmaM = SIGMA_AFTER_FIX_M
        lastAnnouncedDistInt = -1
        legEntryDistInt = -1
        offRouteSteps = 0
        unconfirmedTurnSteps = 0
        DrishyaState.updateIndoorPosition(currentX, currentY)
        Log.d(TAG, "Position calibrated near $nodeId: ($ax, $ay), σ reset to ${SIGMA_AFTER_FIX_M}m")

        val goal = activeGoalToken ?: return
        val pathPos = currentPath.indexOfFirst { it.id == nodeId }
        if (phase == NavPhase.LOST || pathPos < 0) {
            // Fix contradicts the plan (wrong hallway) or we were lost — replan silently.
            Log.i(TAG, "OCR fix at $nodeId is off-plan (phase=$phase) — replanning to $goal")
            planRoute(goal)
        } else {
            // Fix is on the planned path: fast-forward (or rewind) progress to it and
            // re-enter the leg so the next instruction is rebuilt from the true position,
            // with the turn measured from the direction the user faces right now.
            pathIndex = pathPos.coerceAtLeast(1)
            phase = NavPhase.GUIDING
            legJustEntered = true
            facingBearing = headingProvider?.invoke() ?: facingBearing
        }
    }

    /**
     * Finalizes an arrived route: pins the estimated position at the destination node
     * (instead of teleporting back to the lobby, which corrupted the next route) and
     * clears the path so future goals are planned from where the user actually stands.
     */
    @Synchronized
    fun markArrived() {
        currentPath.lastOrNull()?.let {
            currentX = it.x
            currentY = it.y
        }
        shadowX = currentX
        shadowY = currentY
        currentPath = emptyList()
        pathIndex = 0
        activeGoalToken = null
        lastAnnouncedDistInt = -1
        phase = NavPhase.GUIDING
        pendingUrgentText = null
        sigmaM = SIGMA_AFTER_FIX_M
        DrishyaState.updateIndoorPosition(currentX, currentY)
        Log.d(TAG, "Arrived — position pinned at destination ($currentX, $currentY)")
    }

    /** Resets all routing state back to the origin (LOBBY) as a brand-new session. */
    @Synchronized
    fun resetPosition() {
        currentX = 0.0f
        currentY = 0.0f
        shadowX = 0.0f
        shadowY = 0.0f
        // The anchor is the session's one free "true" position; stride calibration
        // measures the first walk from here.
        lastFixX = 0.0f
        lastFixY = 0.0f
        currentPath = emptyList()
        pathIndex = 0
        activeGoalToken = null
        lastAnnouncedDistInt = -1
        legEntryDistInt = -1
        facingBearing = 0f
        legJustEntered = true
        stepsSinceCalibration = 0
        phase = NavPhase.GUIDING
        pendingUrgentText = null
        unconfirmedTurnSteps = 0
        offRouteSteps = 0
        sigmaM = SIGMA_INITIAL_M
        hasEverRouted = false
        DrishyaState.updateIndoorPosition(currentX, currentY)
        Log.d(TAG, "Indoor router position reset to origin")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Routing
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Plans a route from the graph node nearest the current position to [goalToken] (resolved
     * via voice/alias matching). Returns false if the goal isn't recognised or unreachable.
     */
    @Synchronized
    fun setGoal(goalToken: String): Boolean {
        val goalNode = map.resolve(goalToken)
        if (goalNode == null) {
            Log.w(TAG, "Unknown indoor goal: $goalToken")
            currentPath = emptyList()
            activeGoalToken = null
            return false
        }
        return planRoute(goalToken, goalNode)
    }

    /** Shared by setGoal and the OCR wrong-turn recovery replan. */
    private fun planRoute(goalToken: String, resolvedGoal: IndoorNode? = null): Boolean {
        val goalNode = resolvedGoal ?: map.resolve(goalToken) ?: return false
        // Recovering from LOST: the user wandered off-route, and the shadow estimate
        // followed them by raw heading. Plan from THERE — from where they actually
        // stand — so the recovered route's distances are right, not offset by the
        // length of the detour. (An OCR sign fix, when available, overrides this
        // with a true position via recalibratePosition.)
        if (phase == NavPhase.LOST) {
            currentX = shadowX
            currentY = shadowY
            DrishyaState.updateIndoorPosition(currentX, currentY)
            Log.i(TAG, "LOST replan from shadow position (%.2f, %.2f)".format(currentX, currentY))
        }
        val startNode = map.nearestNode(currentX, currentY)
        val path = PathFinder.findPath(map, startNode.id, goalNode.id)
        if (path.isNullOrEmpty()) {
            Log.w(TAG, "No path found from ${startNode.id} to ${goalNode.id}")
            currentPath = emptyList()
            activeGoalToken = null
            return false
        }
        currentPath = path
        pathIndex = if (path.size > 1) 1 else 0
        activeGoalToken = goalToken
        lastAnnouncedDistInt = -1
        legEntryDistInt = -1
        // Anchor the expected heading to the first leg right away — steps can arrive in
        // the window between planning and the first getGuidance() leg entry, and they
        // must not be judged against a stale heading from the previous route.
        if (path.size > 1) {
            expectedHeadingRad = atan2(path[1].x - path[0].x, path[1].y - path[0].y)
        }
        // First goal of a session: the user faces "forward" (map +Y) when they speak, and
        // the heading baseline is re-anchored to match. Chained goals keep the baseline,
        // so the user's live heading tells us which way they actually face right now.
        facingBearing = if (hasEverRouted) (headingProvider?.invoke() ?: 0f) else 0f
        hasEverRouted = true
        legJustEntered = true
        phase = NavPhase.GUIDING
        pendingUrgentText = null
        unconfirmedTurnSteps = 0
        offRouteSteps = 0
        // A replan can't restore trust in the position itself, but give the new route a
        // fighting chance instead of instantly re-tripping the LOST threshold.
        if (sigmaM > SIGMA_REPLAN_CAP_M) sigmaM = SIGMA_REPLAN_CAP_M
        Log.d(TAG, "Route planned: ${path.joinToString(" -> ") { it.id }} (σ=%.1fm)".format(sigmaM))
        return true
    }

    /** id of the final destination of the active route, if any. */
    fun finalDestinationId(): String? = currentPath.lastOrNull()?.id

    /** Spoken name of the final destination of the active route, if any. */
    fun finalDestinationName(): String? = currentPath.lastOrNull()?.displayName

    fun findMentionedNode(text: String) = map.findMentioned(text)

    /**
     * Total walking distance left along the planned path from the current position,
     * or null when no route is active.
     */
    @Synchronized
    fun remainingDistance(): Float? {
        if (currentPath.isEmpty() || pathIndex >= currentPath.size) return null
        var total = 0f
        var fromX = currentX
        var fromY = currentY
        for (i in pathIndex until currentPath.size) {
            val node = currentPath[i]
            val dx = node.x - fromX
            val dy = node.y - fromY
            total += sqrt(dx * dx + dy * dy)
            fromX = node.x
            fromY = node.y
        }
        return total
    }

    /**
     * The turn direction ("left", "slightly right", "around", …) waiting at the end of the
     * current straight run, or null if the route continues straight to the destination.
     * Lets progress reports hint at what comes next without reciting the whole route.
     */
    @Synchronized
    fun upcomingTurn(): String? {
        if (currentPath.isEmpty() || pathIndex >= currentPath.size) return null
        var runBearing = atan2(
            currentPath[pathIndex].x - currentX,
            currentPath[pathIndex].y - currentY
        )
        var i = pathIndex
        while (i + 1 < currentPath.size) {
            val a = currentPath[i]
            val b = currentPath[i + 1]
            val segBearing = atan2(b.x - a.x, b.y - a.y)
            val turnAngle = normalizeAngle(segBearing - runBearing)
            if (abs(turnAngle) > COLLINEAR_TOLERANCE_RAD) return describeTurn(turnAngle)
            runBearing = segBearing
            i++
        }
        return null
    }

    /**
     * Computes what to tell the user right now. Also the router's "tick": pending turns are
     * confirmed against the live heading (so pivoting in place without stepping works),
     * turn timeouts are re-prompted once and then escalate to LOST, and any one-shot
     * correction produced since the last call is delivered (marked urgent).
     */
    @Synchronized
    fun getGuidance(): IndoorGuidance {
        if (currentPath.isEmpty() || pathIndex >= currentPath.size) {
            return IndoorGuidance(instructionText = "Walk forward")
        }

        // Deliver any one-shot correction first (wrong-way, veer, just-entered LOST).
        pendingUrgentText?.let {
            pendingUrgentText = null
            return IndoorGuidance(instructionText = it, urgent = true)
        }

        if (phase == NavPhase.LOST) {
            // Repeated non-urgent so the caller's periodic update re-reads it calmly.
            return IndoorGuidance(instructionText = LOST_INSTRUCTION)
        }

        if (phase == NavPhase.TURN_PENDING) {
            // Live confirmation: the user may pivot in place without taking a step.
            val live = headingProvider?.invoke()
            if (live != null && abs(normalizeAngle(live - expectedHeadingRad)) <= TURN_CONFIRM_TOLERANCE_RAD) {
                confirmTurn()
                // fall through to normal guiding below
            } else {
                val now = clock()
                if (now - turnPendingSinceMs > TURN_CONFIRM_TIMEOUT_MS) {
                    if (!turnReprompted) {
                        turnReprompted = true
                        turnPendingSinceMs = now
                        Log.i(TAG, "Turn not confirmed in time — re-prompting")
                        return IndoorGuidance(instructionText = legInstruction, urgent = true)
                    }
                    enterLost()
                    pendingUrgentText = null
                    return IndoorGuidance(instructionText = LOST_INSTRUCTION, urgent = true)
                }
                return IndoorGuidance(instructionText = legInstruction)
            }
        }

        // Advance through any waypoints already reached (handles large strides / calibration jumps).
        // Intermediate junctions use a TIGHT radius: the snap below teleports the estimate to
        // the corner, so a 1m radius injected up to 1m of unwalked distance at every junction
        // (field-reported as the countdown suddenly dropping right after a turn). Strides
        // clamp exactly onto the waypoint anyway, so 0.5m is enough to catch the transition.
        while (pathIndex < currentPath.size) {
            val target = currentPath[pathIndex]
            val reachRadius = if (pathIndex == currentPath.lastIndex) ARRIVAL_RADIUS_M else WAYPOINT_RADIUS_M
            if (distanceTo(target) > reachRadius) break

            // Snap to the exact waypoint so the next leg's distance is measured from the
            // true corner, not wherever the last stride happened to land within the arrival
            // radius — that residual (e.g. 0.2m short) becomes a diagonal component on the
            // next leg, and ceil() below rounds any nonzero residual up a full extra meter.
            currentX = target.x
            currentY = target.y
            DrishyaState.updateIndoorPosition(currentX, currentY)

            if (pathIndex == currentPath.lastIndex) {
                // Honest arrival: with high σ the estimate alone can't guarantee we're
                // really there, and the destination's own sign confirms via OCR anyway.
                val text = if (sigmaM <= ARRIVAL_CONFIDENT_SIGMA_M) {
                    "Arrived at ${target.displayName}"
                } else {
                    "You should be at ${target.displayName} now. Its door or sign should be nearby."
                }
                return IndoorGuidance(instructionText = text, hasArrived = true)
            }
            pathIndex++
            lastAnnouncedDistInt = -1
            legJustEntered = true
        }

        val prev = currentPath.getOrNull(pathIndex - 1)
        val target = currentPath[pathIndex]
        // Leg bearing from the map graph (waypoint-to-waypoint) is exact and drift-free;
        // fall back to position-relative only if there's no previous waypoint.
        val legBearing = if (prev != null) {
            atan2(target.x - prev.x, target.y - prev.y)
        } else {
            atan2(target.x - currentX, target.y - currentY)
        }

        // Extend the announced distance through upcoming collinear legs so the user hears
        // one continuous run ("walk 5 meters forward") instead of a stop at every hidden
        // corridor junction along a straight corridor.
        var announceDistance = distanceTo(target)
        var announceIndex = pathIndex
        var runBearing = legBearing
        while (announceIndex + 1 < currentPath.size) {
            val a = currentPath[announceIndex]
            val b = currentPath[announceIndex + 1]
            val segBearing = atan2(b.x - a.x, b.y - a.y)
            if (abs(normalizeAngle(segBearing - runBearing)) > COLLINEAR_TOLERANCE_RAD) break
            val sdx = b.x - a.x
            val sdy = b.y - a.y
            announceDistance += sqrt(sdx * sdx + sdy * sdy)
            runBearing = segBearing
            announceIndex++
        }

        val distInt = ceil(announceDistance).toInt().coerceAtLeast(1)
        if (lastAnnouncedDistInt == -1 || distInt < lastAnnouncedDistInt) {
            lastAnnouncedDistInt = distInt
        }

        if (legJustEntered) {
            // Announce this leg once: the turn (from the previous facing) plus the distance.
            val turn = normalizeAngle(legBearing - facingBearing)
            val turnDescriptor = describeTurn(turn)
            expectedHeadingRad = legBearing
            if (turnDescriptor != "straight") {
                // Closed loop: freeze progress until the heading proves the user turned.
                phase = NavPhase.TURN_PENDING
                turnPendingSinceMs = clock()
                turnReprompted = false
                unconfirmedTurnSteps = 0
            }
            facingBearing = legBearing
            legJustEntered = false
            legEntryDistInt = lastAnnouncedDistInt
            lastCountdownDist = lastAnnouncedDistInt
            legInstruction = describeLeg(turnDescriptor, lastAnnouncedDistInt, currentPath[announceIndex])
            legInstructionSpoken = true
        } else if (lastAnnouncedDistInt < legEntryDistInt) {
            // Progressed along the leg — switch from the turn line to a plain forward countdown.
            // The text stays exact; whether it is SPOKEN depends on crossing a milestone.
            if (lastAnnouncedDistInt != lastCountdownDist) {
                legInstructionSpoken =
                    countdownWorthSpeaking(legEntryDistInt, lastCountdownDist, lastAnnouncedDistInt)
                lastCountdownDist = lastAnnouncedDistInt
            }
            legInstruction = describeLeg("straight", lastAnnouncedDistInt, currentPath[announceIndex])
        }
        // else: distance unchanged since entry — keep the same instruction so a just-announced
        // turn isn't immediately overwritten (the caller only re-speaks when the text changes).

        return IndoorGuidance(instructionText = legInstruction, worthSpeaking = legInstructionSpoken)
    }

    private fun distanceTo(node: IndoorNode): Float {
        val dx = node.x - currentX
        val dy = node.y - currentY
        return sqrt(dx * dx + dy * dy)
    }

    private fun describeTurn(turnAngleRad: Float): String {
        val deg = Math.toDegrees(turnAngleRad.toDouble())
        val absDeg = abs(deg)
        // "Straight" band is deliberately wide (±30°): small persistent heading offsets
        // from how the phone is held must not nag "slightly left" at a user who is
        // walking correctly down the corridor.
        return when {
            absDeg <= 30.0 -> "straight"
            absDeg <= 75.0 -> if (deg > 0) "slightly right" else "slightly left"
            absDeg <= 150.0 -> if (deg > 0) "right" else "left"
            else -> "around"
        }
    }

    private fun describeLeg(turnDescriptor: String, distInt: Int, target: IndoorNode): String {
        val unit = if (distInt == 1) "meter" else "meters"
        val destPhrase = if (!target.hidden) " to ${target.displayName}" else ""
        return when (turnDescriptor) {
            "straight" -> "Walk $distInt $unit forward$destPhrase"
            "around" -> "Turn around. $distInt $unit$destPhrase"
            else -> "Turn $turnDescriptor. $distInt $unit$destPhrase"
        }
    }

    private fun normalizeAngle(angleRad: Float): Float {
        var a = angleRad
        while (a > PI) a -= (2 * PI).toFloat()
        while (a < -PI) a += (2 * PI).toFloat()
        return a
    }

    companion object {
        /**
         * Whether a countdown step from [previousDist] to [newDist] metres on a leg that
         * opened at [entryDist] metres should be said aloud.
         *
         * Milestones only: halfway on a leg of 8 m or more, and 2 m before its end on a leg of
         * 4 m or more. The opening line already gave the distance; reading every metre after
         * it was the field-reported chatter (three lines in one second when the step counter
         * misfired), and every line shut the microphone. A jump that skips past a milestone
         * still speaks it, once.
         */
        fun countdownWorthSpeaking(entryDist: Int, previousDist: Int, newDist: Int): Boolean {
            val milestones = buildList {
                if (entryDist >= 8) add(entryDist / 2)
                if (entryDist >= 4) add(2)
            }
            return milestones.any { m -> previousDist > m && newDist <= m }
        }

        // Uncertainty model: σ in meters. Values follow the implementation plan's PDR
        // budget (~0.25 m of drift per meter walked when steps agree with the route).
        private const val SIGMA_INITIAL_M = 1.0f
        private const val SIGMA_AFTER_FIX_M = 1.0f
        private const val SIGMA_GROWTH_ALIGNED = 0.25f
        private const val SIGMA_GROWTH_UNCONFIRMED = 0.5f
        private const val SIGMA_GROWTH_MISALIGNED = 1.0f
        private const val SIGMA_REPLAN_CAP_M = 2.5f
        private const val LOST_SIGMA_M = 4.0f
        // Must sit above the σ a clean fix-free walk of a typical route accumulates
        // (~1.0 + 8m × 0.25 ≈ 3.0) — at 2.5 even perfect walks got the hedged arrival.
        private const val ARRIVAL_CONFIDENT_SIGMA_M = 3.0f

        private val TURN_CONFIRM_TOLERANCE_RAD = Math.toRadians(35.0).toFloat()
        private val OFF_ROUTE_TOLERANCE_RAD = Math.toRadians(40.0).toFloat()
        private const val TURN_CONFIRM_TIMEOUT_MS = 8000L
        // 4 sustained off-heading steps before a veer nag — 3 was one hesitation away
        // from normal walking wobble (field-reported as oversensitive).
        private const val OFF_ROUTE_STEP_LIMIT = 4
        private const val MISSED_TURN_STEP_LIMIT = 3
        // TTS speaking time + human reaction time before any turn correction may fire.
        private const val TURN_REACTION_GRACE_MS = 2500L
        private const val CORRECTION_COOLDOWN_MS = 5000L
        // The lost message was thirty words long and, being urgent, was re-read on every
        // footstep. Standing still and lost, a user needs two facts — stop, and what to do —
        // and every word past those is one they have to wait through before they can speak.

        private const val LOST_INSTRUCTION =
            "Stop. I've lost track of where you are. Say your destination again."
    }
}
