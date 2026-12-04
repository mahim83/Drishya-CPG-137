package com.example.drishya.navigation

import android.content.Context
import android.util.Log
import org.json.JSONObject
import kotlin.math.sqrt

/** A single navigable point in the indoor graph. Hidden nodes are corridor
 * junctions — real and walkable, but not valid voice/OCR destinations. */
data class IndoorNode(
    val id: String,
    val displayName: String,
    val x: Float,
    val y: Float,
    val aliases: List<String> = emptyList(),
    val hidden: Boolean = false
)

/**
 * Loads the indoor navigable graph (nodes + walkable edges) from JSON and resolves
 * voice/OCR tokens to graph nodes. See assets/indoor_map.json for the schema and
 * comments on customizing it to a real floor plan.
 *
 * The primary constructor takes raw JSON so the map (and everything built on it —
 * PathFinder, IndoorRouter) is testable on the JVM without an Android device; the
 * Context constructor is the production path reading from assets.
 *
 * The map is VALIDATED on load and throws [IllegalArgumentException] with a precise
 * message on structural errors (dangling edges, duplicate aliases, disconnected or
 * non-finite nodes). A broken map edit must fail loudly at startup, not surface as
 * a runtime routing surprise mid-walk.
 */
class IndoorMap(json: String) {

    constructor(context: Context, assetName: String = "indoor_map.json") : this(
        loadActiveMapJson(context, assetName)
    )

    companion object {
        /**
         * Words for the same room, used by [resolve] only after an exact miss.
         *
         * Each group holds every form a node id or alias might take: the underscored ids
         * that recording produces, and the spaced forms that appear as aliases. Grouping is
         * deliberately conservative — rooms people genuinely use interchangeably, nothing
         * that could route somebody to the wrong place.
         */
        private val SYNONYMS: List<Set<String>> = listOf(
            setOf("SLEEPING_ROOM", "SLEEPING ROOM", "SLEEPING", "BEDROOM", "BED_ROOM", "BED ROOM"),
            setOf("WASHROOM", "WASH_ROOM", "WASH ROOM", "TOILET", "BATHROOM", "BATH_ROOM", "RESTROOM", "WC"),
            setOf(
                "DRAWING_ROOM", "DRAWING ROOM", "DRAWING", "LIVING_ROOM", "LIVING ROOM",
                "SITTING_ROOM", "SITTING ROOM", "LOUNGE"
            ),
            setOf("STAIRS", "STAIR", "STAIRCASE", "STEPS"),
            setOf("GARDEN", "LAWN", "YARD", "BACKYARD"),
            // Recording names its starting node ENTRANCE; the bundled map calls it LOBBY.
            setOf("LOBBY", "ENTRANCE", "ENTRY", "FOYER", "RECEPTION")
        )

        /**
         * A user-installed map (from the AI floor-plan ingestion flow, see MapStore)
         * takes priority over the bundled asset. If the installed file is missing OR
         * fails validation — corrupt write, stale schema — navigation silently falls
         * back to the bundled map: a bad upload must never crash the service at boot.
         */
        private fun loadActiveMapJson(context: Context, assetName: String): String {
            val userFile = java.io.File(context.filesDir, "indoor_map.json")
            if (userFile.exists()) {
                try {
                    val text = userFile.readText()
                    IndoorMap(text) // full-validation dry run
                    Log.i("IndoorMap", "Using user-installed map (${userFile.length()} bytes)")
                    return text
                } catch (e: Exception) {
                    Log.e("IndoorMap", "User-installed map invalid (${e.message}) — using bundled asset")
                }
            }
            return context.assets.open(assetName).bufferedReader().use { it.readText() }
        }
    }

    val nodes: Map<String, IndoorNode>
    val adjacency: Map<String, List<String>>

    init {
        val root = JSONObject(json)

        val nodesArray = root.getJSONArray("nodes")
        val parsedNodes = LinkedHashMap<String, IndoorNode>()
        for (i in 0 until nodesArray.length()) {
            val n = nodesArray.getJSONObject(i)
            val aliases = mutableListOf<String>()
            if (n.has("aliases")) {
                val aliasArr = n.getJSONArray("aliases")
                for (j in 0 until aliasArr.length()) aliases.add(aliasArr.getString(j).uppercase())
            }
            val id = n.getString("id").uppercase()
            require(!parsedNodes.containsKey(id)) { "Duplicate node id: $id" }
            val node = IndoorNode(
                id = id,
                displayName = n.getString("displayName"),
                x = n.getDouble("x").toFloat(),
                y = n.getDouble("y").toFloat(),
                aliases = aliases,
                hidden = n.optBoolean("hidden", false)
            )
            require(node.x.isFinite() && node.y.isFinite()) { "Non-finite coordinates on node $id" }
            parsedNodes[id] = node
        }
        require(parsedNodes.isNotEmpty()) { "Indoor map has no nodes" }
        nodes = parsedNodes

        // Duplicate alias/id collisions make voice + OCR resolution ambiguous.
        val seenKeys = HashMap<String, String>()
        for (node in nodes.values) {
            for (key in listOf(node.id) + node.aliases) {
                val previous = seenKeys.put(key, node.id)
                require(previous == null || previous == node.id) {
                    "Alias '$key' is claimed by both $previous and ${node.id}"
                }
            }
        }

        val edgesArray = root.getJSONArray("edges")
        val adj = HashMap<String, MutableList<String>>()
        for (i in 0 until edgesArray.length()) {
            val pair = edgesArray.getJSONArray(i)
            val a = pair.getString(0).uppercase()
            val b = pair.getString(1).uppercase()
            require(nodes.containsKey(a)) { "Edge ${i + 1} references unknown node: $a" }
            require(nodes.containsKey(b)) { "Edge ${i + 1} references unknown node: $b" }
            adj.getOrPut(a) { mutableListOf() }.add(b)
            adj.getOrPut(b) { mutableListOf() }.add(a)
        }
        adjacency = adj

        // Every node must be walkable-to: an island node would silently break routing
        // for whichever goal happens to resolve to it.
        val reachable = HashSet<String>()
        val stack = ArrayDeque<String>().apply { add(nodes.keys.first()) }
        while (stack.isNotEmpty()) {
            val id = stack.removeLast()
            if (!reachable.add(id)) continue
            adjacency[id]?.forEach { stack.add(it) }
        }
        val unreachable = nodes.keys - reachable
        require(unreachable.isEmpty()) { "Disconnected node(s) in indoor map: $unreachable" }

        Log.d("IndoorMap", "Loaded and validated ${nodes.size} nodes, ${edgesArray.length()} edges")
    }

    /** Resolves a raw voice token (e.g. "WASHROOM") to its canonical node, checking id then aliases. */
    fun resolve(rawToken: String): IndoorNode? {
        val token = rawToken.uppercase().trim()
        lookUp(token)?.let { return it }

        // ── Same room, different word ──
        //
        // The voice vocabulary normalises a handful of rooms onto the names the BUNDLED
        // demo map happens to use: say "bedroom" and it arrives here as SLEEPING_ROOM.
        // That is fine for the demo map, which carries BEDROOM as an alias — and useless
        // for a map the user recorded themselves, where the node they named out loud is
        // simply BEDROOM. Their own room, on their own active map, could not be reached by
        // the word they had named it with.
        //
        // So a miss falls back through the synonym group and tries the other spellings.
        // Recorded ids use underscores and spoken aliases keep their spaces, so both forms
        // are listed.
        SYNONYMS.firstOrNull { token in it }?.forEach { alt ->
            if (alt != token) lookUp(alt)?.let { return it }
        }
        return null
    }

    /** Exact id, then alias. */
    private fun lookUp(token: String): IndoorNode? {
        nodes[token]?.let { return it }
        return nodes.values.firstOrNull { it.aliases.contains(token) }
    }

    /**
     * Finds the destination whose id or alias appears in [text] — spoken commands and OCR
     * signs alike. Longest keys are tried first so e.g. "SLEEPING ROOM" beats "DRAWING".
     *
     * Underscores count as spaces on both sides: recorded and floor-plan maps store
     * "Common Room" as COMMON_ROOM, while speech and signage have the space. Comparing the
     * literal id meant no multi-word room on a user-built map could be asked for by voice
     * ("take me to the common room" became an outdoor place search). A key that starts or
     * ends with a digit must not touch another digit, so "room 10" is not ROOM_1.
     */
    fun findMentioned(text: String): IndoorNode? {
        val spoken = normalizeForMatch(text)
        val candidates = nodes.values
            .flatMap { node -> (listOf(node.id) + node.aliases).map { key -> normalizeForMatch(key) to node } }
            .filter { it.first.isNotEmpty() }
            .sortedByDescending { it.first.length }
        return candidates.firstOrNull { (key, _) -> mentions(spoken, key) }?.second
    }

    private fun normalizeForMatch(s: String): String =
        s.uppercase().replace('_', ' ').replace(Regex("\\s+"), " ").trim()

    private fun mentions(text: String, key: String): Boolean {
        var from = 0
        while (true) {
            val at = text.indexOf(key, from)
            if (at < 0) return false
            val digitBefore = key.first().isDigit() && at > 0 && text[at - 1].isDigit()
            val end = at + key.length
            val digitAfter = key.last().isDigit() && end < text.length && text[end].isDigit()
            if (!digitBefore && !digitAfter) return true
            from = at + 1
        }
    }

    fun nearestNode(x: Float, y: Float): IndoorNode {
        return nodes.values.minBy { node ->
            val dx = node.x - x
            val dy = node.y - y
            dx * dx + dy * dy
        }
    }

    /**
     * A point ~[offsetMeters] before [nodeId] along its edge back toward the graph. Used to
     * snap OCR calibration to where a sign is typically read from a few steps away, rather
     * than the destination's own coordinate (which the user hasn't physically reached yet —
     * snapping straight to it would falsely declare arrival while still approaching).
     */
    fun approachPoint(nodeId: String, offsetMeters: Float = 1.2f): Pair<Float, Float> {
        val node = nodes[nodeId] ?: return 0f to 0f
        val neighborId = adjacency[nodeId]?.firstOrNull() ?: return node.x to node.y
        val neighbor = nodes[neighborId] ?: return node.x to node.y

        val dx = neighbor.x - node.x
        val dy = neighbor.y - node.y
        val length = sqrt(dx * dx + dy * dy)
        if (length <= offsetMeters || length == 0f) return node.x to node.y

        val t = offsetMeters / length
        return (node.x + dx * t) to (node.y + dy * t)
    }
}
