package com.example.drishya.mapping

import com.example.drishya.navigation.IndoorMap
import kotlin.math.PI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recorder's whole promise is that a map built by walking has REAL distances and a
 * connected graph. These tests walk synthetic routes and assert both.
 */
class MapRecorderTest {

    private val recorder = MapRecorder()

    /** Walks [steps] strides of 0.6 m on the given heading (radians, 0 = map forward). */
    private fun walk(steps: Int, headingRad: Float = 0f, strideM: Float = 0.6f) {
        repeat(steps) { recorder.onStep(strideM, headingRad) }
    }

    private val north = 0f
    private val east = (PI / 2).toFloat()

    @Test
    fun `distance between marks is the distance actually walked`() {
        recorder.start("Entrance")
        walk(10) // 6 m forward
        val result = recorder.mark("Kitchen")

        assertTrue(result is MapRecorder.MarkResult.Added)
        val added = result as MapRecorder.MarkResult.Added
        assertEquals(6.0f, added.distanceFromPreviousM, 0.01f)
        assertEquals(0.0f, added.mark.x, 0.01f)
        assertEquals(6.0f, added.mark.y, 0.01f)
    }

    @Test
    fun `turning is reflected in coordinates`() {
        recorder.start("Entrance")
        walk(5, north) // 3 m up
        walk(5, east)  // 3 m right
        val added = recorder.mark("Bedroom") as MapRecorder.MarkResult.Added
        assertEquals(3.0f, added.mark.x, 0.05f)
        assertEquals(3.0f, added.mark.y, 0.05f)
    }

    @Test
    fun `returning to a marked place closes the loop instead of duplicating it`() {
        recorder.start("Entrance")
        walk(10, north)
        recorder.mark("Kitchen")
        walk(10, east)
        recorder.mark("Hall")
        // Walk back toward the entrance and stop on top of it.
        walk(10, (PI).toFloat())          // back down
        walk(10, (-PI / 2).toFloat())     // back left → near (0,0)

        val result = recorder.mark("Entrance")
        assertTrue("expected a revisit, got $result", result is MapRecorder.MarkResult.Revisited)
        // Still three places, not four.
        assertEquals(3, recorder.markCount)
    }

    @Test
    fun `revisit snaps the estimate back onto the known node`() {
        recorder.start("Entrance")
        walk(10, north)
        recorder.mark("Kitchen")
        // Return with a deliberate 0.6 m of accumulated drift.
        walk(9, (PI).toFloat())
        recorder.mark("Entrance")
        // Position corrected to the anchor's exact coordinates.
        assertEquals(0f, recorder.x, 0.001f)
        assertEquals(0f, recorder.y, 0.001f)
    }

    @Test
    fun `marking the same name twice is treated as a revisit`() {
        recorder.start("Entrance")
        walk(20, north) // far away, so only the NAME matches
        val result = recorder.mark("Entrance")
        assertTrue(result is MapRecorder.MarkResult.Revisited)
        assertEquals(1, recorder.markCount)
    }

    @Test
    fun `produced map passes the same validation navigation uses`() {
        recorder.start("Entrance")
        walk(8, north)
        recorder.mark("Washroom", aliases = listOf("toilet", "bathroom"))
        walk(8, east)
        recorder.mark("Kitchen")

        val json = recorder.finish()
        val map = IndoorMap(json) // would throw on any structural problem

        assertEquals(3, map.nodes.size)
        assertTrue(map.nodes.containsKey("ENTRANCE"))
        assertTrue(map.nodes.containsKey("WASHROOM"))
        // Aliases survive so voice commands resolve.
        assertEquals("WASHROOM", map.resolve("TOILET")?.id)
        assertEquals("WASHROOM", map.resolve("BATHROOM")?.id)
    }

    @Test
    fun `every recorded place is reachable from the anchor`() {
        recorder.start("Entrance")
        walk(5); recorder.mark("Hall")
        walk(5); recorder.mark("Kitchen")
        walk(5); recorder.mark("Bedroom")

        // IndoorMap's constructor rejects disconnected nodes, so this passing IS the check.
        val map = IndoorMap(recorder.finish())
        assertEquals(4, map.nodes.size)
    }

    @Test
    fun `a recording with only the anchor cannot be saved`() {
        recorder.start("Entrance")
        try {
            recorder.finish()
            error("expected finish() to reject a single-node map")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("at least"))
        }
    }

    @Test
    fun `marks are rejected when no recording is running`() {
        val result = recorder.mark("Kitchen")
        assertTrue(result is MapRecorder.MarkResult.Rejected)
        assertFalse(recorder.isRecording)
    }

    @Test
    fun `blank and unusable names are rejected`() {
        recorder.start("Entrance")
        assertTrue(recorder.mark("   ") is MapRecorder.MarkResult.Rejected)
        assertTrue(recorder.mark("!!!") is MapRecorder.MarkResult.Rejected)
    }

    @Test
    fun `cancel discards everything`() {
        recorder.start("Entrance")
        walk(5)
        recorder.mark("Kitchen")
        recorder.cancel()
        assertFalse(recorder.isRecording)
        assertEquals(0, recorder.markCount)
    }

    @Test
    fun `the live trail follows the walk and is downsampled`() {
        recorder.start("Entrance")
        walk(20) // 12 m forward in 0.6 m strides
        val trail = recorder.pathPoints()

        // Sampled at ~0.4 m, so far fewer points than strides, but the shape is kept.
        assertTrue("trail should be downsampled, got ${trail.size}", trail.size in 2..21)
        assertEquals(0f, trail.first()[1], 0.01f)
        assertEquals(12f, trail.last()[1], 0.7f)
        // A straight walk stays on the x = 0 line.
        assertTrue(trail.all { kotlin.math.abs(it[0]) < 0.01f })
    }

    @Test
    fun `cancelling clears the trail so the next recording starts clean`() {
        recorder.start("Entrance")
        walk(10)
        recorder.cancel()
        assertTrue(recorder.pathPoints().isEmpty())

        recorder.start("Entrance")
        assertEquals(1, recorder.pathPoints().size)
    }

    @Test
    fun `marks expose coordinates for the live map`() {
        recorder.start("Entrance")
        walk(10, north)
        recorder.mark("Kitchen")

        val points = recorder.marks()
        assertEquals(2, points.size)
        assertEquals("Entrance", points[0].displayName)
        assertEquals("Kitchen", points[1].displayName)
        assertEquals(6f, points[1].y, 0.01f)
    }

    @Test
    fun `total distance counts every metre walked, including backtracking`() {
        recorder.start("Entrance")
        walk(10, north)          // 6 m out
        recorder.mark("Kitchen")
        walk(10, (PI).toFloat()) // 6 m back — displacement 0, but 12 m walked
        assertEquals(12f, recorder.totalDistanceM, 0.01f)
        // Distance since the last mark is the leg, not the total.
        assertEquals(6f, recorder.distanceSinceMarkM, 0.01f)
    }

    @Test
    fun `marking resets the leg distance but not the total`() {
        recorder.start("Entrance")
        walk(5)
        recorder.mark("Hall")
        assertEquals(0f, recorder.distanceSinceMarkM, 0.01f)
        assertEquals(3f, recorder.totalDistanceM, 0.01f)
    }

    @Test
    fun `a cancelled recording can be restored intact`() {
        recorder.start("Entrance")
        walk(10, north)
        recorder.mark("Kitchen")
        walk(10, east)
        recorder.mark("Hall")

        recorder.cancel()
        assertFalse(recorder.isRecording)
        assertEquals(0, recorder.markCount)
        assertTrue(recorder.canUndoCancel)

        assertTrue(recorder.undoCancel())
        assertTrue("undo must resume recording", recorder.isRecording)
        assertEquals(3, recorder.markCount)
        assertEquals(listOf("Entrance", "Kitchen", "Hall"), recorder.markNames())
        // Position and measurements survive, so the walk continues where it left off.
        assertEquals(6f, recorder.x, 0.05f)
        assertEquals(6f, recorder.y, 0.05f)
        assertEquals(12f, recorder.totalDistanceM, 0.05f)
    }

    @Test
    fun `a restored recording still saves a valid map`() {
        recorder.start("Entrance")
        walk(10, north)
        recorder.mark("Kitchen")
        recorder.cancel()
        recorder.undoCancel()

        walk(10, east)
        recorder.mark("Hall")

        val map = IndoorMap(recorder.finish())
        assertEquals(3, map.nodes.size)
    }

    @Test
    fun `starting a new recording gives up the undo buffer`() {
        recorder.start("Entrance")
        walk(5)
        recorder.mark("Kitchen")
        recorder.cancel()
        assertTrue(recorder.canUndoCancel)

        recorder.start("Entrance") // a fresh walk replaces what was held
        assertFalse(recorder.canUndoCancel)
        assertFalse(recorder.undoCancel())
    }

    @Test
    fun `undo does nothing when a recording is already running`() {
        recorder.start("Entrance")
        walk(5)
        recorder.mark("Kitchen")
        assertFalse("must not clobber a live recording", recorder.undoCancel())
        assertEquals(2, recorder.markCount)
    }

    @Test
    fun `undo with nothing cancelled is refused`() {
        assertFalse(recorder.undoCancel())
    }

    /**
     * The number spoken at mark time must be the number the map holds.
     *
     * These were two different quantities — the announcement used path length, the map used
     * the gap between node coordinates — so a recorded map appeared to disagree with what
     * the user had just been told, and looked broken when it wasn't.
     */
    @Test
    fun `announced distance equals the distance stored in the map`() {
        recorder.start("Entrance")
        walk(5, north)
        walk(5, east) // an L-shaped walk: path length 6 m, straight line ~4.24 m
        val added = recorder.mark("Kitchen") as MapRecorder.MarkResult.Added

        val places = recorder.marks()
        val dx = places[1].x - places[0].x
        val dy = places[1].y - places[0].y
        val onMap = kotlin.math.sqrt(dx * dx + dy * dy)

        assertEquals(onMap, added.distanceFromPreviousM, 0.01f)
        // The walked path is still reported separately — it is what exposes a bad stride.
        assertEquals(6f, added.walkedFromPreviousM, 0.01f)
        assertTrue(
            "an L-shaped walk is longer than the straight line",
            added.walkedFromPreviousM > added.distanceFromPreviousM
        )
    }

    @Test
    fun `a straight walk reports the same figure either way`() {
        recorder.start("Entrance")
        walk(10, north)
        val added = recorder.mark("Kitchen") as MapRecorder.MarkResult.Added
        assertEquals(6f, added.distanceFromPreviousM, 0.01f)
        assertEquals(6f, added.walkedFromPreviousM, 0.01f)
    }

    /**
     * A recorded map has to be as NAVIGABLE as the hand-built demo map, which models its
     * corridor with hidden junction nodes. Marks alone give a straight edge between two
     * rooms, so a walk that goes down a hallway and turns left would be stored as a diagonal
     * through the walls — and guidance would say "walk straight" at someone who must turn.
     */
    @Test
    fun `a corridor that bends is stored as a bend, not a diagonal`() {
        recorder.start("Entrance")
        walk(15, north) // 9 m down the hallway
        walk(15, east)  // turn left, 9 m to the room
        recorder.mark("Kitchen")

        val map = IndoorMap(recorder.finish())

        // The corner survives as a hidden waypoint, so the graph follows the walk.
        val hidden = map.nodes.values.filter { it.hidden }
        assertEquals(1, hidden.size)
        val corner = hidden.first()
        assertEquals(9f, corner.y, 1.6f)
        assertEquals(0f, corner.x, 1.6f)

        // Kitchen is NOT wired straight to Entrance — the route goes via the corner.
        assertFalse(
            "a bending walk must not become a straight edge",
            map.adjacency["ENTRANCE"]?.contains("KITCHEN") == true
        )
    }

    @Test
    fun `a straight corridor adds no waypoints at all`() {
        recorder.start("Entrance")
        walk(20, north)
        recorder.mark("Kitchen")

        val map = IndoorMap(recorder.finish())
        assertTrue(
            "dead-reckoning wander must not fabricate corners",
            map.nodes.values.none { it.hidden }
        )
        assertTrue(map.adjacency["ENTRANCE"]?.contains("KITCHEN") == true)
    }

    @Test
    fun `waypoints stay out of the spoken destination list`() {
        recorder.start("Entrance")
        walk(15, north)
        walk(15, east)
        recorder.mark("Kitchen")

        val map = IndoorMap(recorder.finish())
        // Nobody wants to be offered "corner 3" as a place to go.
        assertTrue(map.nodes.values.filter { !it.hidden }.map { it.id }
            .containsAll(listOf("ENTRANCE", "KITCHEN")))
        assertEquals(2, map.nodes.values.count { !it.hidden })
    }

    @Test
    fun `a map with waypoints is still fully connected`() {
        recorder.start("Entrance")
        walk(12, north); walk(12, east)
        recorder.mark("Kitchen")
        walk(12, north); walk(12, (-PI / 2).toFloat())
        recorder.mark("Washroom")

        // IndoorMap's constructor rejects disconnected graphs, so this passing IS the check.
        val map = IndoorMap(recorder.finish())
        assertTrue(map.nodes.values.count { it.hidden } >= 2)
        assertEquals(3, map.nodes.values.count { !it.hidden })
    }

    @Test
    fun `spoken names become valid graph ids`() {
        assertEquals("SLEEPING_ROOM", MapRecorder.sanitizeId("sleeping room"))
        assertEquals("KITCHEN", MapRecorder.sanitizeId("  Kitchen  "))
        assertEquals("ROOM_2", MapRecorder.sanitizeId("Room #2"))
    }

    // ── Rooms off a shared corridor ──
    //
    // The ordinary way to record a hostel: walk the corridor, step INTO each room, mark it,
    // step back out. Each leg (room → corridor → next room) is a Z whose corridor strays
    // only ~1.5 m from the room-to-room line, so the corners were simplified away and the
    // rooms were joined by diagonals through the walls; and the corridor point walked on
    // every leg became a separate node each time, so routes detoured through every room
    // marked earlier.

    private val west = (-PI / 2).toFloat()

    /** Entrance, then rooms off a corridor every 3 m: left, right, left, right, stairs ahead. */
    private fun recordHostelWalkingIntoRooms(): IndoorMap {
        recorder.start("Entrance")
        walk(5, north); walk(7, west); recorder.mark("Common Room"); walk(7, east)
        walk(5, north); walk(5, east); recorder.mark("Room 101"); walk(5, west)
        walk(5, north); walk(5, west); recorder.mark("Room 102"); walk(5, east)
        walk(5, north); walk(5, east); recorder.mark("Washroom"); walk(5, west)
        walk(5, north); recorder.mark("Stairs")
        return IndoorMap(recorder.finish())
    }

    private fun roomsOnRoute(map: IndoorMap, from: String, to: String): List<String> {
        val path = com.example.drishya.navigation.PathFinder.findPath(map, from, to)
            ?: throw AssertionError("no route $from -> $to")
        return path.drop(1).dropLast(1).filter { !it.hidden }.map { it.id }
    }

    @Test
    fun `rooms off a corridor are reached along the corridor, not through other rooms`() {
        val map = recordHostelWalkingIntoRooms()
        for (room in listOf("COMMON_ROOM", "ROOM_101", "ROOM_102", "WASHROOM", "STAIRS")) {
            assertEquals("route to $room passes through rooms", emptyList<String>(), roomsOnRoute(map, "ENTRANCE", room))
        }
        assertEquals(emptyList<String>(), roomsOnRoute(map, "ROOM_101", "ROOM_102"))
    }

    @Test
    fun `rooms off a corridor are never joined by a diagonal through the wall`() {
        val map = recordHostelWalkingIntoRooms()
        val rooms = listOf("COMMON_ROOM", "ROOM_101", "ROOM_102", "WASHROOM")
        for (a in rooms) for (b in rooms) {
            assertFalse("$a joined straight to $b", map.adjacency[a]?.contains(b) == true)
        }
    }

    @Test
    fun `a corridor point walked on several legs becomes one shared junction`() {
        val map = recordHostelWalkingIntoRooms()
        // One junction per side-room doorway (y = 3, 6, 9, 12), however often it was walked.
        assertEquals(4, map.nodes.values.count { it.hidden })
    }

    @Test
    fun `marked names are saved with capitals, as the recogniser does not give them`() {
        recorder.start("Entrance")
        walk(5, north)
        recorder.mark("washroom")
        walk(5, east)
        recorder.mark("room 101 OPD")
        val names = recorder.marks().map { it.displayName }
        assertEquals(listOf("Entrance", "Washroom", "Room 101 OPD"), names)
    }
}
