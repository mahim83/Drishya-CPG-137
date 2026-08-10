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
}
