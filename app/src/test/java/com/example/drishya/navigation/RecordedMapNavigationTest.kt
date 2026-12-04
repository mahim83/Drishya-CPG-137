package com.example.drishya.navigation

import com.example.drishya.mapping.MapRecorder
import com.example.drishya.mapping.MapSchemaTranslator
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Both ways of building a map, end to end through the real router: the map that comes out
 * must guide a walker to every room with the right turns. Each half is tested on its own
 * elsewhere; this catches the gaps between them (e.g. a recorded map that validates and is
 * connected, yet routes someone through a wall).
 *
 * The layout is test_floorplans/sample_map_2_hostel.png: a corridor running forward from
 * the entrance with rooms off it every 3 m — Common Room left, Room 101 right, Room 102
 * left, Washroom right — and the stairs at the end.
 */
class RecordedMapNavigationTest {

    private val forward = 0f
    private val left = (-PI / 2).toFloat()
    private val right = (PI / 2).toFloat()

    /** Walks [json]'s map from the start to [goal] as a walker would; returns all that was said. */
    private fun walkTo(json: String, goal: String): List<String> {
        val map = IndoorMap(json)
        var now = 100_000L
        val router = IndoorRouter(IndoorMap(json)).apply { clock = { now } }
        assertTrue("setGoal $goal", router.setGoal(goal))
        val path = PathFinder.findPath(map, map.nearestNode(0f, 0f).id, map.resolve(goal)!!.id)!!
        val said = arrayListOf(router.getGuidance().instructionText)
        var guidance = router.getGuidance()
        var next = 1
        var steps = 0
        while (!guidance.hasArrived && steps < 300) {
            val last = next >= path.size - 1
            val node = path[next.coerceAtMost(path.size - 1)]
            val (tx, ty) = if (last) map.approachPoint(node.id) else node.x to node.y
            if (!last && hypot(tx - router.currentX, ty - router.currentY) < 0.3f) { next++; continue }
            now += 600
            router.recordStep(0.5f, atan2(tx - router.currentX, ty - router.currentY))
            guidance = router.getGuidance()
            if (guidance.instructionText != said.last()) said.add(guidance.instructionText)
            steps++
        }
        assertTrue("never arrived at $goal: $said", guidance.hasArrived)
        return said
    }

    private fun assertTurns(json: String, goal: String, direction: String) {
        val said = walkTo(json, goal)
        assertTrue("$goal should say 'Turn $direction': $said", said.any { it.startsWith("Turn $direction") })
    }

    private fun MapRecorder.walk(metres: Float, heading: Float) {
        repeat((metres / 0.5f).toInt()) { onStep(0.5f, heading) }
    }

    @Test
    fun `a map recorded by walking into each room guides to every room`() {
        val r = MapRecorder()
        r.start("Entrance")
        r.walk(3f, forward); r.walk(4f, left); r.mark("Common Room"); r.walk(4f, right)
        r.walk(3f, forward); r.walk(3f, right); r.mark("Room 101"); r.walk(3f, left)
        r.walk(3f, forward); r.walk(3f, left); r.mark("Room 102"); r.walk(3f, right)
        r.walk(3f, forward); r.walk(3f, right); r.mark("Washroom"); r.walk(3f, left)
        r.walk(3f, forward); r.mark("Stairs")
        val json = r.finish()

        assertTurns(json, "COMMON_ROOM", "left")
        assertTurns(json, "ROOM_101", "right")
        assertTurns(json, "ROOM_102", "left")
        assertTurns(json, "WASHROOM", "right")
        walkTo(json, "STAIRS")
    }

    @Test
    fun `a map recorded by marking at each door guides to every room`() {
        val r = MapRecorder()
        r.start("Entrance")
        for (room in listOf("Common Room", "Room 101", "Room 102", "Washroom", "Stairs")) {
            r.walk(3f, forward); r.mark(room)
        }
        val json = r.finish()
        for (id in listOf("COMMON_ROOM", "ROOM_101", "ROOM_102", "WASHROOM", "STAIRS")) walkTo(json, id)
    }

    @Test
    fun `a floor plan in the ingestFloorPlan schema guides to every room`() {
        // What the server's prompt asks the model for: image-pixel orientation (x right,
        // y DOWN), type landmark|junction, edges as {from,to}.
        val modelOutput = """
        {"nodes":[
          {"id":"ENTRANCE","x":10,"y":18,"displayName":"Entrance","type":"landmark"},
          {"id":"J1","x":10,"y":15,"type":"junction"},
          {"id":"COMMON_ROOM","x":6,"y":15,"displayName":"Common Room","type":"landmark","aliases":["LOUNGE"]},
          {"id":"J2","x":10,"y":12,"type":"junction"},
          {"id":"ROOM_101","x":13,"y":12,"displayName":"Room 101","type":"landmark"},
          {"id":"J3","x":10,"y":9,"type":"junction"},
          {"id":"ROOM_102","x":7,"y":9,"displayName":"Room 102","type":"landmark"},
          {"id":"J4","x":10,"y":6,"type":"junction"},
          {"id":"WASHROOM","x":13,"y":6,"displayName":"Washroom","type":"landmark","aliases":["TOILET"]},
          {"id":"STAIRS","x":10,"y":3,"displayName":"Stairs","type":"landmark"}
        ],"edges":[
          {"from":"ENTRANCE","to":"J1"},{"from":"J1","to":"COMMON_ROOM"},{"from":"J1","to":"J2"},
          {"from":"J2","to":"ROOM_101"},{"from":"J2","to":"J3"},{"from":"J3","to":"ROOM_102"},
          {"from":"J3","to":"J4"},{"from":"J4","to":"WASHROOM"},{"from":"J4","to":"STAIRS"}
        ]}
        """.trimIndent()
        val json = MapSchemaTranslator.translate(modelOutput).mapJson

        assertTurns(json, "COMMON_ROOM", "left")
        assertTurns(json, "ROOM_101", "right")
        assertTurns(json, "ROOM_102", "left")
        assertTurns(json, "TOILET", "right")
        walkTo(json, "STAIRS")
    }
}
