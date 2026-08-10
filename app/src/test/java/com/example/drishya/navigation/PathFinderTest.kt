package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class PathFinderTest {

    private val map = IndoorMap(TEST_MAP_JSON)

    @Test
    fun `finds direct corridor route to washroom`() {
        val path = PathFinder.findPath(map, "LOBBY", "WASHROOM")!!
        assertEquals(listOf("LOBBY", "JUNCTION_Y3", "JUNCTION_Y5", "WASHROOM"), path.map { it.id })
    }

    @Test
    fun `finds multi-junction route to stairs`() {
        val path = PathFinder.findPath(map, "LOBBY", "STAIRS")!!
        assertEquals(
            listOf("LOBBY", "JUNCTION_Y3", "JUNCTION_Y5", "JUNCTION_Y8", "JUNCTION_Y10", "STAIRS"),
            path.map { it.id }
        )
    }

    @Test
    fun `start equals goal returns single node`() {
        val path = PathFinder.findPath(map, "LOBBY", "LOBBY")!!
        assertEquals(listOf("LOBBY"), path.map { it.id })
    }

    @Test
    fun `routes between two rooms via shared corridor`() {
        val path = PathFinder.findPath(map, "WASHROOM", "SLEEPING_ROOM")!!
        assertEquals(
            listOf("WASHROOM", "JUNCTION_Y5", "JUNCTION_Y8", "SLEEPING_ROOM"),
            path.map { it.id }
        )
    }
}
