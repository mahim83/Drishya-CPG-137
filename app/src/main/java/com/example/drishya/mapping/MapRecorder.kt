package com.example.drishya.mapping

import com.example.drishya.navigation.IndoorMap
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds an indoor map by WALKING it.
 *
 * The user stands at the entrance, starts a recording, and walks to each place they care
 * about, saying "mark kitchen" when they arrive. Every verified stride is dead-reckoned
 * into an (x, y) offset, so the distance between two marks is the distance the user
 * actually walked — not a guess.
 *
 * This exists because the two previous ways to get a map both fall short in a home:
 *  - the AI floor-plan flow needs a printed floor plan, which a house doesn't have;
 *  - and its coordinates are proportional guesses, so announced metres can be far off.
 * A recorded map is metrically true by construction, and needs no network at all.
 *
 * Coordinate frame matches IndoorMap: +Y is forward from the start point, +X is right,
 * origin (0,0) at the anchor. Headings are relative to the user's facing when recording
 * starts, which is exactly the convention IndoorRouter expects for a session's first goal.
 *
 * Pure Kotlin with no Android dependencies, so the whole graph-building behaviour is
 * unit-testable on the JVM.
 */
class MapRecorder {

    /** A place the user named, at the position they were standing when they named it. */
    data class Mark(
        val id: String,
        val displayName: String,
        val x: Float,
        val y: Float,
        val aliases: List<String> = emptyList()
    )

    /** Outcome of a mark request, so the caller can speak the right thing back. */
    sealed class MarkResult {
        /**
         * A new place was recorded.
         *
         * [distanceFromPreviousM] is the STRAIGHT-LINE gap to the previous mark — the same
         * quantity stored in the map and later spoken during navigation, so what the user
         * hears while recording is what the map actually contains.
         *
         * [walkedFromPreviousM] is the path they physically walked to get here. It is the
         * larger of the two whenever the route curved or turned, and it is the number that
         * reveals a bad stride estimate — but it is NOT what the map stores, so announcing
         * it made a recorded map look wrong when it wasn't.
         */
        data class Added(
            val mark: Mark,
            val distanceFromPreviousM: Float,
            val walkedFromPreviousM: Float
        ) : MarkResult()

        /** The user returned to somewhere already marked — recorded as a loop closure. */
        data class Revisited(val mark: Mark) : MarkResult()

        data class Rejected(val reason: String) : MarkResult()
    }

    private val marks = LinkedHashMap<String, Mark>()

    /** Walked connections between mark ids, in the order they were created. */
    private val edges = LinkedHashSet<Pair<String, String>>()

    /**
     * One walked leg between two marks, with the breadcrumbs actually covered.
     *
     * Keeping the shape is what makes a recorded map navigable rather than merely correct.
     * Marks alone give a straight edge between two rooms, so a route that really goes down
     * a corridor and turns left is stored as a diagonal through the walls — and guidance
     * then says "walk straight 12 metres" at someone who needs to turn. The bundled demo
     * map avoids this with hand-placed hidden junction nodes; this recovers the same thing
     * from the walk itself.
     */
    private class Leg(val from: String, val to: String, val points: List<FloatArray>)

    private val legs = ArrayList<Leg>()

    /** Where in [path] the current leg began. */
    private var pathIndexAtLastMark = 0

    private var recording = false
    private var anchorId: String? = null
    private var lastMarkId: String? = null

    /** Live dead-reckoned position relative to the anchor, in metres. */
    var x: Float = 0f
        private set

    var y: Float = 0f
        private set

    /** Metres walked since the previous mark — what the next edge length will be. */
    private var distanceSinceMark = 0f

    /** Every metre walked this recording, including backtracking. Shown live so the user
     * can sanity-check the stride estimate against a distance they already know. */
    var totalDistanceM: Float = 0f
        private set

    /** Metres since the last mark, for the live readout. */
    val distanceSinceMarkM: Float get() = distanceSinceMark

    /**
     * Downsampled breadcrumb of where the user has walked, for the live on-screen map.
     * Every stride would be far more detail than a 300 px canvas can show, so points are
     * only kept once the user has moved [PATH_SAMPLE_M] from the last one.
     */
    private val path = ArrayList<FloatArray>()

    /** Snapshot of the walked path as (x, y) pairs. */
    fun pathPoints(): List<FloatArray> = synchronized(path) { path.map { it.copyOf() } }

    /** Snapshot of every recorded place, for drawing and for the UI list. */
    fun marks(): List<Mark> = marks.values.toList()

    private fun addPathPoint(force: Boolean = false) {
        synchronized(path) {
            val last = path.lastOrNull()
            if (!force && last != null) {
                val dx = x - last[0]
                val dy = y - last[1]
                if (dx * dx + dy * dy < PATH_SAMPLE_M * PATH_SAMPLE_M) return
            }
            path.add(floatArrayOf(x, y))
            // A very long walk must not grow without bound; drop the oldest detail first.
            if (path.size > MAX_PATH_POINTS) path.removeAt(0)
        }
    }

    val isRecording: Boolean get() = recording
    val markCount: Int get() = marks.size

    /** Names captured so far, for UI display and spoken summaries. */
    fun markNames(): List<String> = marks.values.map { it.displayName }

    /**
     * Begins a recording at the user's current position, which becomes (0,0).
     * [anchorName] is where the route will later be assumed to start — normally the
     * building entrance, because that is where a returning user actually begins.
     */
    fun start(anchorName: String): MarkResult {
        cancelledSnapshot = null // a fresh walk replaces anything held for undo
        marks.clear()
        edges.clear()
        legs.clear()
        pathIndexAtLastMark = 0
        x = 0f
        y = 0f
        distanceSinceMark = 0f
        totalDistanceM = 0f
        recording = true
        lastMarkId = null
        anchorId = null
        synchronized(path) { path.clear() }
        addPathPoint(force = true)

        val result = mark(anchorName)
        if (result is MarkResult.Added) {
            anchorId = result.mark.id
        } else {
            recording = false
        }
        return result
    }

    /**
     * Integrates one verified stride. Called for every step while recording; the heading
     * is relative to the facing captured when recording started.
     */
    fun onStep(strideM: Float, headingRad: Float) {
        if (!recording) return
        x += strideM * sin(headingRad)
        y += strideM * cos(headingRad)
        distanceSinceMark += strideM
        totalDistanceM += strideM
        addPathPoint()
    }

    /**
     * Records the user's current position as a named place.
     *
     * If they are standing within [REVISIT_RADIUS_M] of somewhere already marked, this is
     * treated as returning to it rather than as a new place: an edge is added instead of a
     * duplicate node. That is implicit LOOP CLOSURE, and it is what stops a walked circuit
     * from producing two "kitchen" nodes a metre apart.
     */
    fun mark(rawName: String, aliases: List<String> = emptyList()): MarkResult {
        if (!recording) return MarkResult.Rejected("Recording is not running.")

        // The recogniser returns "kitchen", "room 101"; the map list and the screen should say
        // "Kitchen", "Room 101". Only first letters are raised, so "OPD" and "iPhone" survive.
        val displayName = rawName.trim().split(Regex("\\s+"))
            .joinToString(" ") { w -> w.replaceFirstChar { it.uppercaseChar() } }
        if (displayName.isBlank()) return MarkResult.Rejected("That place needs a name.")

        val id = sanitizeId(displayName)
        if (id.isBlank()) return MarkResult.Rejected("That name can't be used for a place.")

        // Returning to an already-known place, either by name or by position.
        val existingById = marks[id]
        val nearest = nearestMark()
        val revisited = existingById
            ?: nearest?.takeIf { distanceTo(it) <= REVISIT_RADIUS_M }

        if (revisited != null) {
            lastMarkId?.let { previous ->
                if (previous != revisited.id) {
                    captureLeg(previous, revisited.id)
                    connect(previous, revisited.id)
                }
            }
            // Snap the estimate back onto the known node: the user is physically here, so
            // this is a free drift correction mid-recording.
            x = revisited.x
            y = revisited.y
            addPathPoint(force = true) // the snap itself is part of the walked shape
            pathIndexAtLastMark = synchronized(path) { path.size }
            distanceSinceMark = 0f
            lastMarkId = revisited.id
            return MarkResult.Revisited(revisited)
        }

        val mark = Mark(
            id = id,
            displayName = displayName,
            x = x,
            y = y,
            aliases = aliases.map { sanitizeId(it) }.filter { it.isNotBlank() && it != id }
        )
        val previous = lastMarkId?.let { marks[it] }
        marks[id] = mark
        val walked = distanceSinceMark
        // What the map will hold: the gap between the two node positions.
        val straightLine = previous?.let {
            val dx = mark.x - it.x
            val dy = mark.y - it.y
            sqrt(dx * dx + dy * dy)
        } ?: 0f
        lastMarkId?.let {
            captureLeg(it, id)
            connect(it, id)
        }
        lastMarkId = id
        pathIndexAtLastMark = synchronized(path) { path.size }
        distanceSinceMark = 0f
        return MarkResult.Added(mark, straightLine, walked)
    }

    /**
     * A cancelled recording, kept so it can be put back.
     *
     * Discarding is irreversible in a way saving is not: a wrongly-saved map is deleted in
     * one tap, but a wrongly-discarded walk has to be walked again. Speech recognition is
     * the least reliable input this app has, so "stop mapping" is held for a moment rather
     * than acted on destructively.
     */
    private class Snapshot(
        val marks: LinkedHashMap<String, Mark>,
        val edges: LinkedHashSet<Pair<String, String>>,
        val path: List<FloatArray>,
        val anchorId: String?,
        val lastMarkId: String?,
        val x: Float,
        val y: Float,
        val distanceSinceMark: Float,
        val totalDistanceM: Float
    )

    private var cancelledSnapshot: Snapshot? = null

    /** True while a cancelled recording is still recoverable. */
    val canUndoCancel: Boolean get() = cancelledSnapshot != null

    /**
     * Puts back the most recently cancelled recording and resumes it.
     * Returns false when there is nothing to restore.
     */
    fun undoCancel(): Boolean {
        val snap = cancelledSnapshot ?: return false
        if (recording) return false // a new recording already replaced it
        marks.clear()
        marks.putAll(snap.marks)
        edges.clear()
        edges.addAll(snap.edges)
        synchronized(path) {
            path.clear()
            path.addAll(snap.path)
        }
        anchorId = snap.anchorId
        lastMarkId = snap.lastMarkId
        x = snap.x
        y = snap.y
        distanceSinceMark = snap.distanceSinceMark
        totalDistanceM = snap.totalDistanceM
        recording = true
        cancelledSnapshot = null
        return true
    }

    /** Discards the recording. Recoverable via [undoCancel] until a new one starts. */
    fun cancel() {
        if (recording) {
            cancelledSnapshot = Snapshot(
                marks = LinkedHashMap(marks),
                edges = LinkedHashSet(edges),
                path = synchronized(path) { path.map { it.copyOf() } },
                anchorId = anchorId,
                lastMarkId = lastMarkId,
                x = x,
                y = y,
                distanceSinceMark = distanceSinceMark,
                totalDistanceM = totalDistanceM
            )
        }
        recording = false
        marks.clear()
        edges.clear()
        lastMarkId = null
        anchorId = null
        x = 0f
        y = 0f
        distanceSinceMark = 0f
        totalDistanceM = 0f
        synchronized(path) { path.clear() }
    }

    /**
     * Closes the recording and emits map JSON in IndoorMap's schema.
     *
     * The result is VALIDATED by constructing a real [IndoorMap] — the same strict check
     * navigation runs at startup — so a recording that somehow produced a broken graph
     * fails here, loudly, instead of surfacing as a routing surprise mid-walk.
     *
     * @throws IllegalStateException when there is nothing usable to save.
     * @throws IllegalArgumentException when the produced graph fails validation.
     */
    fun finish(): String {
        check(recording) { "No recording is running." }
        check(marks.size >= MIN_MARKS) {
            "A map needs at least $MIN_MARKS places. Walk to another room and mark it."
        }
        recording = false

        val json = buildJson()
        IndoorMap(json) // hard gate: identical validation to navigation's own
        return json
    }

    /** Straight-line metres from the live position to [mark]. */
    private fun distanceTo(mark: Mark): Float {
        val dx = mark.x - x
        val dy = mark.y - y
        return sqrt(dx * dx + dy * dy)
    }

    private fun nearestMark(): Mark? = marks.values.minByOrNull { distanceTo(it) }

    /** Stores the breadcrumbs walked since the last mark as this leg's shape. */
    private fun captureLeg(from: String, to: String) {
        val slice = synchronized(path) {
            if (pathIndexAtLastMark >= path.size) emptyList()
            else path.subList(pathIndexAtLastMark, path.size).map { it.copyOf() }
        }
        legs.add(Leg(from, to, slice))
    }

    /**
     * Reduces a walked leg to its CORNERS.
     *
     * Ramer–Douglas–Peucker: keep the point furthest from the straight line between the
     * ends, recurse on both halves, and discard anything closer than the tolerance. A
     * straight corridor collapses to nothing — no waypoints, one edge, exactly as before —
     * while an L-shaped walk keeps the bend that makes it an L.
     *
     * Working from the walk rather than from a turn-angle threshold matters because dead
     * reckoning wanders: a real corridor is never a perfectly straight line of samples, and
     * a per-step angle test would emit a "corner" every time the heading wobbled.
     */
    private fun simplify(points: List<FloatArray>, toleranceM: Float): List<FloatArray> {
        if (points.size < 3) return points
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.size - 1] = true
        simplifyRange(points, 0, points.size - 1, toleranceM, keep)
        return points.filterIndexed { index, _ -> keep[index] }
    }

    private fun simplifyRange(
        points: List<FloatArray>,
        first: Int,
        last: Int,
        toleranceM: Float,
        keep: BooleanArray
    ) {
        if (last <= first + 1) return
        var worstIndex = -1
        var worstDistance = 0f
        for (i in first + 1 until last) {
            val d = perpendicularDistance(points[i], points[first], points[last])
            if (d > worstDistance) {
                worstDistance = d
                worstIndex = i
            }
        }
        if (worstDistance <= toleranceM || worstIndex < 0) return
        keep[worstIndex] = true
        simplifyRange(points, first, worstIndex, toleranceM, keep)
        simplifyRange(points, worstIndex, last, toleranceM, keep)
    }

    private fun perpendicularDistance(p: FloatArray, a: FloatArray, b: FloatArray): Float {
        val abx = b[0] - a[0]
        val aby = b[1] - a[1]
        val lenSq = abx * abx + aby * aby
        if (lenSq <= 1e-6f) {
            val dx = p[0] - a[0]
            val dy = p[1] - a[1]
            return sqrt(dx * dx + dy * dy)
        }
        val t = (((p[0] - a[0]) * abx + (p[1] - a[1]) * aby) / lenSq).coerceIn(0f, 1f)
        val dx = p[0] - (a[0] + t * abx)
        val dy = p[1] - (a[1] + t * aby)
        return sqrt(dx * dx + dy * dy)
    }

    private fun distanceBetween(a: FloatArray, bx: Float, by: Float): Float {
        val dx = a[0] - bx
        val dy = a[1] - by
        return sqrt(dx * dx + dy * dy)
    }

    /** Records a walkable connection. Undirected, so store it one way only. */
    private fun connect(a: String, b: String) {
        if (a == b) return
        if (edges.contains(b to a)) return
        edges.add(a to b)
    }

    private fun buildJson(): String {
        val nodesArray = JSONArray()
        for (mark in marks.values) {
            val node = JSONObject()
                .put("id", mark.id)
                .put("displayName", mark.displayName)
                // Rounded to centimetres: dead reckoning is nowhere near precise enough to
                // justify float noise, and round numbers make a saved map readable.
                .put("x", Math.round(mark.x * 100.0) / 100.0)
                .put("y", Math.round(mark.y * 100.0) / 100.0)
            if (mark.aliases.isNotEmpty()) {
                node.put("aliases", JSONArray().apply { mark.aliases.forEach { put(it) } })
            }
            nodesArray.put(node)
        }

        // ── Corridor shape ──
        // Each leg's corners become HIDDEN waypoint nodes chained between its two marks,
        // so a route that bends is stored as a bend. Hidden keeps them out of the spoken
        // destination list — nobody wants to be offered "corner 3" as a place to go — while
        // the router still uses them for bearings, turn instructions and progress.
        val edgesArray = JSONArray()
        val emitted = HashSet<Pair<String, String>>()
        var waypointCount = 0

        fun addEdge(a: String, b: String) {
            if (a == b) return
            // Undirected: an edge already stored either way round is the same connection.
            if (emitted.contains(a to b) || emitted.contains(b to a)) return
            emitted.add(a to b)
            edgesArray.put(JSONArray().put(a).put(b))
        }

        // ── Corners are SHARED across legs ──
        //
        // Recording a corridor with rooms off it means walking the same corridor point on
        // leg after leg: into the common room, back out through the junction, on to room
        // 101. Giving each leg its own copy of that junction made the graph a chain in
        // walking order, so the route to room 101 went INTO the common room and out again.
        // And a room → corridor → next-room leg is a Z whose corridor strays only ~1.5 m
        // from the room-to-room line, so simplification alone dropped its corners and joined
        // the rooms by a diagonal through the wall.
        //
        // So: points an earlier leg found, and marked places a walk goes right past, are
        // kept on every leg that passes through them (as the SAME node); simplification then
        // runs between those, and a new corner landing on an existing one reuses it.
        val junctions = ArrayList<Triple<String, Float, Float>>() // id, x, y

        fun nearestJunction(p: FloatArray): Triple<String, Float, Float>? =
            junctions.filter { (_, jx, jy) -> distanceBetween(p, jx, jy) <= JUNCTION_MERGE_M }
                .minByOrNull { (_, jx, jy) -> distanceBetween(p, jx, jy) }

        val legged = HashSet<Pair<String, String>>()
        for (leg in legs) {
            val from = marks[leg.from] ?: continue
            val to = marks[leg.to] ?: continue
            legged.add(leg.from to leg.to)
            val points = leg.points

            // The endpoints are the marks themselves; anything hugging them adds a node
            // without adding shape.
            fun clearOfEnds(p: FloatArray) =
                distanceBetween(p, from.x, from.y) > WAYPOINT_MIN_GAP_M &&
                    distanceBetween(p, to.x, to.y) > WAYPOINT_MIN_GAP_M

            // Pass-throughs: for each known node, the point of this walk closest to it.
            val passedThrough = HashMap<Int, String>() // point index → node id
            val known = junctions.map { (id, jx, jy) -> Triple(id, floatArrayOf(jx, jy), JUNCTION_MERGE_M) } +
                marks.values.filter { it.id != from.id && it.id != to.id }
                    .map { Triple(it.id, floatArrayOf(it.x, it.y), WAYPOINT_MIN_GAP_M) }
            for ((id, at, radius) in known) {
                val closest = points.indices.minByOrNull { distanceBetween(points[it], at[0], at[1]) } ?: continue
                val p = points[closest]
                if (distanceBetween(p, at[0], at[1]) <= radius && clearOfEnds(p) && closest !in passedThrough) {
                    passedThrough[closest] = id
                }
            }

            val keep = BooleanArray(points.size)
            if (points.isNotEmpty()) {
                keep[0] = true
                keep[points.size - 1] = true
            }
            passedThrough.keys.forEach { keep[it] = true }
            val anchors = keep.indices.filter { keep[it] }
            for (k in 0 until anchors.size - 1) {
                simplifyRange(points, anchors[k], anchors[k + 1], SIMPLIFY_TOLERANCE_M, keep)
            }

            var previous = leg.from
            var newOnThisLeg = 0
            for (i in 1 until points.size - 1) {
                if (!keep[i]) continue
                val p = points[i]
                val id = passedThrough[i] ?: run {
                    if (!clearOfEnds(p)) return@run null
                    nearestJunction(p)?.first ?: run {
                        if (newOnThisLeg >= MAX_WAYPOINTS_PER_LEG) return@run null
                        newOnThisLeg++
                        val created = "WAY_${++waypointCount}"
                        junctions.add(Triple(created, p[0], p[1]))
                        nodesArray.put(
                            JSONObject()
                                .put("id", created)
                                .put("displayName", "Corner")
                                .put("x", Math.round(p[0] * 100.0) / 100.0)
                                .put("y", Math.round(p[1] * 100.0) / 100.0)
                                .put("hidden", true)
                        )
                        created
                    }
                } ?: continue
                if (id == previous) continue
                addEdge(previous, id)
                previous = id
            }
            addEdge(previous, leg.to)
        }

        // Any connection without a recorded leg (loop closures back to an earlier mark)
        // still needs its direct edge, or the graph loses the shortcut the user walked.
        for ((a, b) in edges) {
            if (a to b in legged) continue
            addEdge(a, b)
        }

        return JSONObject()
            .put(
                "_comment",
                "Recorded by walking on ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(java.util.Date())}. Distances are measured strides, not estimates. " +
                    "Start navigation standing at ${marks.values.firstOrNull()?.displayName ?: "the start"}, " +
                    "facing the way you faced when recording began."
            )
            .put("nodes", nodesArray)
            .put("edges", edgesArray)
            .toString(2)
    }

    companion object {
        /** Standing this close to a known place means you are AT it, not somewhere new. */
        const val REVISIT_RADIUS_M = 1.5f

        /** Anchor plus at least one destination — below that there is nothing to route. */
        const val MIN_MARKS = 2

        /** Breadcrumb spacing for the live map, in metres. */
        private const val PATH_SAMPLE_M = 0.4f

        /**
         * How far a walked point must sit off the straight line before it counts as a
         * corner. Set above the wander of dead reckoning down a straight corridor, so an
         * ordinary hallway produces no waypoints at all and only real turns survive.
         */
        private const val SIMPLIFY_TOLERANCE_M = 1.5f

        /**
         * A corner this close to a mark adds a node without adding shape. Also how close a
         * walk must pass a marked place (a door on the corridor) to be routed through it.
         */
        private const val WAYPOINT_MIN_GAP_M = 1.0f

        /**
         * Corners this close together are the same corridor point walked again, and become
         * one shared junction. Same allowance as [REVISIT_RADIUS_M]: the dead-reckoning
         * drift between two passes that the recorder already treats as "the same place".
         */
        private const val JUNCTION_MERGE_M = REVISIT_RADIUS_M

        /** Guards against a wandering recording burying one leg in waypoints. */
        private const val MAX_WAYPOINTS_PER_LEG = 8

        /** Upper bound on retained breadcrumbs, so a long walk can't grow without limit. */
        private const val MAX_PATH_POINTS = 2000

        /** Voice/UI names → graph ids, matching IndoorMap's uppercase convention. */
        fun sanitizeId(raw: String): String =
            raw.trim().uppercase()
                .replace(Regex("[^A-Z0-9]+"), "_")
                .trim('_')
    }
}
