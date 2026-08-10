package com.example.drishya.navigation

import java.util.PriorityQueue
import kotlin.math.sqrt

/** A* pathfinding over an [IndoorMap] graph. Edge weight = Euclidean distance between nodes. */
object PathFinder {

    fun findPath(map: IndoorMap, startId: String, goalId: String): List<IndoorNode>? {
        val goal = map.nodes[goalId] ?: return null
        if (map.nodes[startId] == null) return null
        if (startId == goalId) return listOf(goal)

        fun heuristic(id: String): Float {
            val n = map.nodes[id] ?: return Float.MAX_VALUE
            val dx = n.x - goal.x
            val dy = n.y - goal.y
            return sqrt(dx * dx + dy * dy)
        }

        fun edgeCost(aId: String, bId: String): Float {
            val a = map.nodes[aId] ?: return Float.MAX_VALUE
            val b = map.nodes[bId] ?: return Float.MAX_VALUE
            val dx = a.x - b.x
            val dy = a.y - b.y
            return sqrt(dx * dx + dy * dy)
        }

        val gScore = HashMap<String, Float>().apply { put(startId, 0f) }
        val cameFrom = HashMap<String, String>()
        val open = PriorityQueue<Pair<String, Float>>(compareBy { it.second })
        open.add(startId to heuristic(startId))
        val visited = HashSet<String>()

        while (open.isNotEmpty()) {
            val (currentId, _) = open.poll() ?: break
            if (currentId == goalId) {
                return reconstructPath(map, cameFrom, currentId)
            }
            if (!visited.add(currentId)) continue

            val neighbors = map.adjacency[currentId] ?: emptyList()
            for (neighborId in neighbors) {
                val tentativeG = (gScore[currentId] ?: Float.MAX_VALUE) + edgeCost(currentId, neighborId)
                if (tentativeG < (gScore[neighborId] ?: Float.MAX_VALUE)) {
                    cameFrom[neighborId] = currentId
                    gScore[neighborId] = tentativeG
                    open.add(neighborId to (tentativeG + heuristic(neighborId)))
                }
            }
        }
        return null // Goal unreachable from start in the current graph
    }

    private fun reconstructPath(map: IndoorMap, cameFrom: Map<String, String>, goalId: String): List<IndoorNode> {
        val path = mutableListOf(goalId)
        var current = goalId
        while (cameFrom.containsKey(current)) {
            current = cameFrom.getValue(current)
            path.add(current)
        }
        path.reverse()
        return path.mapNotNull { map.nodes[it] }
    }
}
