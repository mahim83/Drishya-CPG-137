package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class IndoorMapTest {

    private val map = IndoorMap(TEST_MAP_JSON)

    @Test
    fun `resolves canonical id and aliases`() {
        assertEquals("WASHROOM", map.resolve("WASHROOM")?.id)
        assertEquals("WASHROOM", map.resolve("toilet")?.id)
        assertEquals("SLEEPING_ROOM", map.resolve("Bedroom")?.id)
        assertNull(map.resolve("CAFETERIA"))
    }

    @Test
    fun `findMentioned matches OCR text by longest key first`() {
        assertEquals("WASHROOM", map.findMentioned("THIS WAY TO WASHROOM ->")?.id)
        assertEquals("SLEEPING_ROOM", map.findMentioned("bedroom is here")?.id)
        assertNull(map.findMentioned("random corridor text"))
    }

    @Test
    fun `rejects edge referencing unknown node`() {
        val bad = """{"nodes":[{"id":"A","displayName":"A","x":0,"y":0}],"edges":[["A","GHOST"]]}"""
        assertThrows(IllegalArgumentException::class.java) { IndoorMap(bad) }
    }

    @Test
    fun `rejects duplicate alias across nodes`() {
        val bad = """{"nodes":[
            {"id":"A","displayName":"A","x":0,"y":0,"aliases":["HALL"]},
            {"id":"B","displayName":"B","x":1,"y":0,"aliases":["HALL"]}
        ],"edges":[["A","B"]]}"""
        assertThrows(IllegalArgumentException::class.java) { IndoorMap(bad) }
    }

    @Test
    fun `rejects disconnected node`() {
        val bad = """{"nodes":[
            {"id":"A","displayName":"A","x":0,"y":0},
            {"id":"B","displayName":"B","x":1,"y":0},
            {"id":"ISLAND","displayName":"I","x":9,"y":9}
        ],"edges":[["A","B"]]}"""
        assertThrows(IllegalArgumentException::class.java) { IndoorMap(bad) }
    }

    @Test
    fun `a room the user named themselves resolves under the spoken synonym`() {
        // The voice vocabulary normalises "bedroom" onto SLEEPING_ROOM, which is what the
        // BUNDLED map calls that room. A map the user recorded themselves simply has a node
        // called BEDROOM — so their own room, on their own active map, could not be reached
        // by the word they had named it with. Reported as "bedroom is on my active map, why
        // is it not on this map".
        val recorded = """
            {
              "nodes": [
                { "id": "ENTRANCE", "displayName": "Entrance", "x": 0.0, "y": 0.0 },
                { "id": "BEDROOM", "displayName": "Bedroom", "x": 0.0, "y": 4.0 }
              ],
              "edges": [["ENTRANCE", "BEDROOM"]]
            }
        """.trimIndent()
        val map = IndoorMap(recorded)

        assertEquals("BEDROOM", map.resolve("SLEEPING_ROOM")?.id)
        assertEquals("BEDROOM", map.resolve("BEDROOM")?.id)
        // The recorder's own starting node answers to the bundled map's word for it too.
        assertEquals("ENTRANCE", map.resolve("LOBBY")?.id)
    }

    @Test
    fun `synonyms never invent a room the map does not have`() {
        val onlyEntrance = """
            {
              "nodes": [
                { "id": "ENTRANCE", "displayName": "Entrance", "x": 0.0, "y": 0.0 },
                { "id": "KITCHEN", "displayName": "Kitchen", "x": 0.0, "y": 3.0 }
              ],
              "edges": [["ENTRANCE", "KITCHEN"]]
            }
        """.trimIndent()
        val map = IndoorMap(onlyEntrance)
        assertNull(map.resolve("SLEEPING_ROOM"))
        assertNull(map.resolve("WASHROOM"))
        assertNull(map.resolve("GARDEN"))
    }

    // ── Multi-word rooms on user-built maps ──
    // Recorded and floor-plan maps store "Common Room" as COMMON_ROOM; speech and signs
    // have spaces. Matching only the literal id sent "take me to the common room" to an
    // outdoor place search.

    private val numberedRooms = IndoorMap(
        """
        {
          "nodes": [
            { "id": "ENTRANCE", "displayName": "Entrance", "x": 0.0, "y": 0.0 },
            { "id": "COMMON_ROOM", "displayName": "Common Room", "x": 0.0, "y": 3.0 },
            { "id": "ROOM_1", "displayName": "Room 1", "x": 0.0, "y": 6.0 },
            { "id": "ROOM_101", "displayName": "Room 101", "x": 0.0, "y": 9.0 }
          ],
          "edges": [["ENTRANCE", "COMMON_ROOM"], ["COMMON_ROOM", "ROOM_1"], ["ROOM_1", "ROOM_101"]]
        }
        """.trimIndent()
    )

    @Test
    fun `findMentioned matches multi-word ids written with spaces`() {
        assertEquals("COMMON_ROOM", numberedRooms.findMentioned("TAKE ME TO THE COMMON ROOM")?.id)
        assertEquals("ROOM_101", numberedRooms.findMentioned("take me to room 101")?.id)
        assertEquals("COMMON_ROOM", numberedRooms.findMentioned("COMMON   ROOM ->")?.id)
    }

    @Test
    fun `a room number never matches inside a longer number`() {
        assertEquals("ROOM_1", numberedRooms.findMentioned("go to room 1")?.id)
        assertNull(numberedRooms.findMentioned("go to room 10"))
        assertNull(numberedRooms.findMentioned("go to room 1010"))
    }

    @Test
    fun `spoken multi-word rooms classify as indoor destinations, not place searches`() {
        val resolver: (String) -> String? = { numberedRooms.findMentioned(it)?.id }
        assertEquals(
            "COMMON_ROOM",
            com.example.drishya.voice.IntentClassifier.classify("take me to the common room", resolver)
        )
        assertEquals(
            "ROOM_101",
            com.example.drishya.voice.IntentClassifier.classify("take me to room 101", resolver)
        )
    }
}
