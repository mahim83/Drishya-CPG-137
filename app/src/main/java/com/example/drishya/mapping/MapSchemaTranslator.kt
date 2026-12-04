package com.example.drishya.mapping

import com.example.drishya.navigation.IndoorMap
import kotlin.math.atan2
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Converts the AI floor-plan schema (type: landmark|junction, edges as {from,to})
 * into Drishya's indoor_map.json schema (hidden junctions, edges as ["A","B"] pairs),
 * cleaning up the model's usual imperfections along the way:
 *
 *  - ids sanitized/uniquified, displayNames derived when missing
 *  - coordinates re-centered on the entrance-like anchor node and Y-FLIPPED
 *    (image y grows downward; the map's +Y means "forward into the building")
 *  - self-loops, duplicate edges, and edges to unknown nodes dropped
 *  - nodes unreachable from the anchor pruned (the model often draws an island room)
 *
 * The final JSON is validated by constructing a real [IndoorMap] — the same strict
 * validator navigation uses — so nothing structurally broken can ever be installed.
 * Throws [IllegalArgumentException] with a user-presentable reason on failure.
 */
object MapSchemaTranslator {

    data class TranslationResult(
        /** Validated JSON in Drishya's indoor_map schema, ready to install. */
        val mapJson: String,
        /** Speakable names of the walkable destinations, for the success announcement. */
        val locationNames: List<String>,
        /** Rooms the model drew but never connected — dropped, and worth telling the user. */
        val prunedNames: List<String>,
        /** The node the map is anchored on (position 0,0 — where the user should start). */
        val anchorName: String,
        /** Which destination the corridor leaving the anchor points toward ("forward"). */
        val forwardHint: String?,
        /** True when the user supplied a real measurement and coordinates were rescaled. */
        val scaleApplied: Boolean = false,
        /** The AI's name for the place (its printed title, or a short description), if any. */
        val aiName: String? = null
    )

    /**
     * [longestCorridorHintM]: the real length of the building's longest straight walk,
     * measured by the user. The AI only guesses scale from image proportions; one real
     * measurement rescales every coordinate uniformly (proportions are trustworthy,
     * absolute meters are not).
     */
    fun translate(rawModelText: String, longestCorridorHintM: Float? = null): TranslationResult {
        val root = try {
            JSONObject(stripToJsonObject(rawModelText))
        } catch (e: JSONException) {
            throw IllegalArgumentException("The AI response was not valid JSON")
        }

        // ── Nodes ──
        val nodesIn = root.optJSONArray("nodes")
            ?: throw IllegalArgumentException("The AI response contains no rooms")
        data class Node(
            val id: String, val displayName: String, var x: Float, var y: Float,
            val hidden: Boolean, val aliases: List<String>
        )
        val nodes = LinkedHashMap<String, Node>()
        val idRemap = HashMap<String, String>() // model's original id → sanitized unique id
        for (i in 0 until nodesIn.length()) {
            val n = nodesIn.optJSONObject(i) ?: continue
            val originalId = n.optString("id")
            if (originalId.isBlank()) continue
            var id = sanitizeId(originalId)
            if (id.isBlank()) continue
            var suffix = 2
            while (nodes.containsKey(id)) id = "${sanitizeId(originalId)}_${suffix++}"
            idRemap[originalId] = id

            val aliases = mutableListOf<String>()
            n.optJSONArray("aliases")?.let { arr ->
                for (j in 0 until arr.length()) {
                    val a = sanitizeAlias(arr.optString(j))
                    // Generic signage words are poison: aliases feed OCR matching, and a
                    // room aliased "EXIT" teleports the position estimate to it whenever
                    // the camera reads any exit sign in the corridor (observed live —
                    // the model aliases entrances as EXIT/FRONT DOOR). Short aliases are
                    // dropped too: 2-3 letters substring-match OCR noise constantly.
                    if (a.length >= 4 && a !in BLOCKED_ALIASES) aliases.add(a)
                }
            }
            nodes[id] = Node(
                id = id,
                displayName = n.optString("displayName").ifBlank { deriveDisplayName(id) },
                x = n.optDouble("x", Double.NaN).toFloat(),
                y = n.optDouble("y", Double.NaN).toFloat(),
                hidden = n.optString("type").equals("junction", ignoreCase = true),
                aliases = aliases
            )
        }
        nodes.values.removeAll { it.x.isNaN() || it.y.isNaN() }
        if (nodes.size < 2) throw IllegalArgumentException("The AI found fewer than two usable rooms")

        // Duplicate aliases across rooms would make voice commands ambiguous — keep the first.
        val claimed = HashSet(nodes.keys)
        val dedupedAliases = nodes.mapValues { (_, node) ->
            node.aliases.filter { claimed.add(it) }
        }

        // ── Anchor + coordinate frame ──
        // Re-center on the entrance-like node and flip Y: image coordinates grow downward,
        // but the router's +Y means "forward" from the starting point.
        val anchor = nodes.values.firstOrNull { node ->
            ANCHOR_HINTS.any { node.id.contains(it) }
        } ?: nodes.values.firstOrNull { !it.hidden } ?: nodes.values.first()
        val ax = anchor.x
        val ay = anchor.y
        for (node in nodes.values) {
            val nx = node.x - ax
            val ny = ay - node.y // recenter + Y-flip in one move
            node.x = (nx * 100).roundToInt() / 100f
            node.y = (ny * 100).roundToInt() / 100f
        }

        // ── Edges ──
        val edgesIn = root.optJSONArray("edges") ?: JSONArray()
        val edgeSet = LinkedHashSet<Pair<String, String>>()
        for (i in 0 until edgesIn.length()) {
            val e = edgesIn.optJSONObject(i) ?: continue
            val from = idRemap[e.optString("from")] ?: sanitizeId(e.optString("from"))
            val to = idRemap[e.optString("to")] ?: sanitizeId(e.optString("to"))
            if (from == to) continue
            if (!nodes.containsKey(from) || !nodes.containsKey(to)) continue
            edgeSet.add(if (from < to) from to to else to to from)
        }
        if (edgeSet.isEmpty()) throw IllegalArgumentException("The AI drew no walkable connections between rooms")

        // ── Merge connected nodes that are practically on top of each other ──
        var mergedSomething = true
        while (mergedSomething) {
            mergedSomething = false
            for ((a, b) in edgeSet.toList()) {
                val na = nodes[a] ?: continue
                val nb = nodes[b] ?: continue
                val dx = na.x - nb.x
                val dy = na.y - nb.y
                if (dx * dx + dy * dy >= MIN_NODE_SEPARATION_M * MIN_NODE_SEPARATION_M) continue
                // Keep the room over the junction, and never drop the anchor node.
                var keep = if (na.hidden && !nb.hidden) b else a
                if (keep != anchor.id && (a == anchor.id || b == anchor.id)) keep = anchor.id
                val drop = if (keep == a) b else a
                nodes.remove(drop)
                val rewired = edgeSet.map { (x, y) ->
                    val nx = if (x == drop) keep else x
                    val ny = if (y == drop) keep else y
                    if (nx < ny) nx to ny else ny to nx
                }.filter { it.first != it.second }
                edgeSet.clear()
                edgeSet.addAll(rewired)
                mergedSomething = true
                break
            }
        }

        // ── Prune anything the anchor can't reach ──
        // The model regularly emits an island room with no corridor; dropping it (and
        // saying so) beats rejecting the whole map.
        val adjacency = HashMap<String, MutableList<String>>()
        for ((a, b) in edgeSet) {
            adjacency.getOrPut(a) { mutableListOf() }.add(b)
            adjacency.getOrPut(b) { mutableListOf() }.add(a)
        }
        val reachable = HashSet<String>()
        val stack = ArrayDeque<String>().apply { add(anchor.id) }
        while (stack.isNotEmpty()) {
            val id = stack.removeLast()
            if (!reachable.add(id)) continue
            adjacency[id]?.forEach { stack.add(it) }
        }
        val pruned = nodes.values.filter { it.id !in reachable }
        val prunedNames = pruned.filter { !it.hidden }.map { it.displayName }
        pruned.forEach { nodes.remove(it.id) }
        edgeSet.removeAll { (a, b) -> a !in reachable || b !in reachable }
        if (nodes.size < 2) throw IllegalArgumentException("The map's rooms are not connected to the entrance")

        // ── Optional real-world rescale from one user measurement ──
        // The building's longest bounding-box side approximates its longest corridor.
        var scaleApplied = false
        if (longestCorridorHintM != null && longestCorridorHintM > 1f) {
            val spanX = nodes.values.maxOf { it.x } - nodes.values.minOf { it.x }
            val spanY = nodes.values.maxOf { it.y } - nodes.values.minOf { it.y }
            val span = maxOf(spanX, spanY)
            if (span > 0.1f) {
                val factor = longestCorridorHintM / span
                for (node in nodes.values) {
                    node.x = (node.x * factor * 100).roundToInt() / 100f
                    node.y = (node.y * factor * 100).roundToInt() / 100f
                }
                scaleApplied = true
            }
        }

        // ── Emit Drishya schema ──
        val outNodes = JSONArray()
        for (node in nodes.values) {
            val o = JSONObject()
                .put("id", node.id)
                .put("displayName", node.displayName)
                .put("x", node.x.toDouble())
                .put("y", node.y.toDouble())
            if (node.hidden) o.put("hidden", true)
            dedupedAliases[node.id]?.takeIf { it.isNotEmpty() }?.let { aliases ->
                o.put("aliases", JSONArray(aliases))
            }
            outNodes.put(o)
        }
        val outEdges = JSONArray()
        for ((a, b) in edgeSet) outEdges.put(JSONArray(listOf(a, b)))
        val mapJson = JSONObject().put("nodes", outNodes).put("edges", outEdges).toString(2)

        // Final gate: the SAME validator navigation runs at startup. If this throws,
        // nothing gets installed and the current map stays in place.
        val validated = IndoorMap(mapJson)

        val names = validated.nodes.values.filter { !it.hidden }.map { it.displayName }
        return TranslationResult(
            mapJson = mapJson,
            locationNames = names,
            prunedNames = prunedNames,
            anchorName = anchor.displayName,
            forwardHint = forwardHint(validated, anchor.id),
            scaleApplied = scaleApplied,
            aiName = MapNaming.clean(root.optString("name", ""))
        )
    }

    /** Names the destination the anchor's most-forward corridor leads toward. */
    private fun forwardHint(map: IndoorMap, anchorId: String): String? {
        val anchorNode = map.nodes[anchorId] ?: return null
        val neighborId = map.adjacency[anchorId]
            ?.minByOrNull { id ->
                val n = map.nodes[id] ?: return@minByOrNull Double.MAX_VALUE
                // Most-forward = bearing closest to +Y.
                Math.abs(atan2((n.x - anchorNode.x).toDouble(), (n.y - anchorNode.y).toDouble()))
            } ?: return null
        // Walk forward through hidden junctions to a named room, so the hint is speakable.
        var current = neighborId
        var previous = anchorId
        repeat(4) {
            val node = map.nodes[current] ?: return null
            if (!node.hidden) return node.displayName
            val next = map.adjacency[current]?.firstOrNull { it != previous } ?: return null
            previous = current
            current = next
        }
        return null
    }

    /** Trims chatter and markdown fences down to the outermost JSON object. */
    fun stripToJsonObject(raw: String): String {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        require(start >= 0 && end > start) { "The AI response was not valid JSON" }
        return raw.substring(start, end + 1)
    }

    private fun sanitizeId(raw: String): String =
        raw.trim().uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_')

    private fun sanitizeAlias(raw: String): String = raw.trim().uppercase()

    private fun deriveDisplayName(id: String): String =
        id.split('_').filter { it.isNotBlank() }
            .joinToString(" ") { word -> word.lowercase().replaceFirstChar { it.uppercase() } }

    private val ANCHOR_HINTS = listOf("LOBBY", "ENTRANCE", "RECEPTION", "MAIN_DOOR", "HALL", "FOYER")

    // Words that appear on real corridor signage (or collide with voice commands like
    // EXIT/STOP) and therefore must never become room aliases.
    private val BLOCKED_ALIASES = setOf(
        "EXIT", "ENTRY", "ENTRANCE", "DOOR", "FRONT DOOR", "BACK DOOR", "FIRE",
        "FIRE EXIT", "PUSH", "PULL", "OPEN", "CLOSED", "WELCOME", "PRIVATE",
        "NO ENTRY", "THIS WAY", "ROOM", "STOP"
    )

    // Connected nodes closer than this get merged: the model likes dropping a junction
    // centimeters from a doorway, which creates sub-stride route legs that make the
    // guidance flap between turn announcements.
    private const val MIN_NODE_SEPARATION_M = 0.75f
}
