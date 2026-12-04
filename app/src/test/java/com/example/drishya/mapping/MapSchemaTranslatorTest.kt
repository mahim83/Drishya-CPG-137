package com.example.drishya.mapping

import com.example.drishya.navigation.IndoorMap
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MapSchemaTranslatorTest {

    /** A typical Gemini floor-plan response in the ingestion schema. */
    private val geminiResponse = """
    {
      "nodes": [
        { "id": "LOBBY", "x": 5.0, "y": 10.0, "displayName": "Lobby", "type": "landmark", "aliases": ["EXIT", "FOYER"] },
        { "id": "J1", "x": 5.0, "y": 7.0, "displayName": "Junction 1", "type": "junction" },
        { "id": "WASHROOM", "x": 2.0, "y": 7.0, "displayName": "Washroom", "type": "landmark", "aliases": ["TOILET"] },
        { "id": "KITCHEN", "x": 5.0, "y": 3.0, "displayName": "Kitchen", "type": "landmark" },
        { "id": "STORAGE", "x": 15.0, "y": 15.0, "displayName": "Storage", "type": "landmark" }
      ],
      "edges": [
        { "from": "LOBBY", "to": "J1" },
        { "from": "J1", "to": "WASHROOM" },
        { "from": "J1", "to": "KITCHEN" },
        { "from": "GHOST", "to": "KITCHEN" },
        { "from": "KITCHEN", "to": "KITCHEN" }
      ]
    }
    """.trimIndent()

    @Test
    fun `translates gemini schema into a valid drishya map`() {
        val result = MapSchemaTranslator.translate(geminiResponse)
        // Must load through the real navigation validator without throwing.
        val map = IndoorMap(result.mapJson)

        // Junction became hidden; landmark stayed visible.
        assertTrue(map.nodes.getValue("J1").hidden)
        assertTrue(!map.nodes.getValue("WASHROOM").hidden)
        // Aliases survive so voice commands work on the generated map.
        assertEquals("WASHROOM", map.resolve("TOILET")?.id)
    }

    @Test
    fun `recenters on the lobby anchor and flips the image y axis`() {
        val result = MapSchemaTranslator.translate(geminiResponse)
        val map = IndoorMap(result.mapJson)

        assertEquals("Lobby", result.anchorName)
        assertEquals(0f, map.nodes.getValue("LOBBY").x, 0.001f)
        assertEquals(0f, map.nodes.getValue("LOBBY").y, 0.001f)
        // Image y DECREASES toward the top of the plan; map y must INCREASE (forward).
        assertEquals(3f, map.nodes.getValue("J1").y, 0.001f)
        assertEquals(7f, map.nodes.getValue("KITCHEN").y, 0.001f)
        assertEquals(-3f, map.nodes.getValue("WASHROOM").x, 0.001f)
    }

    @Test
    fun `prunes rooms the model never connected and reports them`() {
        val result = MapSchemaTranslator.translate(geminiResponse)
        val map = IndoorMap(result.mapJson)

        assertNull(map.nodes["STORAGE"])
        assertEquals(listOf("Storage"), result.prunedNames)
        // Ghost edges and self-edges silently dropped, everything else intact.
        assertEquals(setOf("LOBBY", "J1", "WASHROOM", "KITCHEN"), map.nodes.keys)
    }

    @Test
    fun `speakable summary lists only walkable destinations`() {
        val result = MapSchemaTranslator.translate(geminiResponse)
        assertEquals(listOf("Lobby", "Washroom", "Kitchen"), result.locationNames)
        assertTrue(result.forwardHint in listOf("Washroom", "Kitchen"))
    }

    @Test
    fun `reads the AI's name for the place, and has none when the AI gave none`() {
        val named = geminiResponse.replaceFirst("{", "{ \"name\": \"COLLEGE BLOCK C\",")
        assertEquals("College Block C", MapSchemaTranslator.translate(named).aiName)
        assertNull(MapSchemaTranslator.translate(geminiResponse).aiName)
    }

    @Test
    fun `tolerates markdown fences and chatter around the json`() {
        val wrapped = "Here is your map!\n```json\n$geminiResponse\n```\nEnjoy."
        val result = MapSchemaTranslator.translate(wrapped)
        IndoorMap(result.mapJson) // must still validate
    }

    @Test
    fun `rejects non-json chatter with a presentable error`() {
        assertThrows(IllegalArgumentException::class.java) {
            MapSchemaTranslator.translate("I could not read this floor plan, sorry!")
        }
    }

    @Test
    fun `rejects a map with no connections`() {
        val noEdges = """{"nodes":[
            {"id":"A","x":0,"y":0,"displayName":"A","type":"landmark"},
            {"id":"B","x":5,"y":0,"displayName":"B","type":"landmark"}
        ],"edges":[]}"""
        assertThrows(IllegalArgumentException::class.java) {
            MapSchemaTranslator.translate(noEdges)
        }
    }

    @Test
    fun `signage words never become aliases but real synonyms survive`() {
        // "EXIT" as an alias would let any corridor exit sign teleport the position
        // estimate to the lobby via OCR recalibration.
        val map = IndoorMap(MapSchemaTranslator.translate(geminiResponse).mapJson)
        assertNull(map.resolve("EXIT"))
        assertEquals("LOBBY", map.resolve("FOYER")?.id)
    }

    @Test
    fun `merges junctions dropped on top of rooms`() {
        // J_TIGHT is 30cm from the washroom — a sub-stride leg that made guidance flap.
        val tight = """{
          "nodes": [
            { "id": "LOBBY", "x": 0.0, "y": 10.0, "displayName": "Lobby", "type": "landmark" },
            { "id": "J_TIGHT", "x": 0.0, "y": 5.3, "displayName": "J", "type": "junction" },
            { "id": "WASHROOM", "x": 0.0, "y": 5.0, "displayName": "Washroom", "type": "landmark" }
          ],
          "edges": [
            { "from": "LOBBY", "to": "J_TIGHT" },
            { "from": "J_TIGHT", "to": "WASHROOM" }
          ]
        }"""
        val map = IndoorMap(MapSchemaTranslator.translate(tight).mapJson)
        // The junction folded into the room; the corridor connects lobby → washroom directly.
        assertEquals(setOf("LOBBY", "WASHROOM"), map.nodes.keys)
        assertEquals(listOf("WASHROOM"), map.adjacency["LOBBY"])
    }

    @Test
    fun `real corridor measurement rescales all coordinates uniformly`() {
        // Post-flip fixture span is 7m tall; a 14m real corridor doubles everything.
        val result = MapSchemaTranslator.translate(geminiResponse, longestCorridorHintM = 14f)
        assertTrue(result.scaleApplied)
        val map = IndoorMap(result.mapJson)
        assertEquals(14f, map.nodes.getValue("KITCHEN").y, 0.01f)
        assertEquals(6f, map.nodes.getValue("J1").y, 0.01f)
        assertEquals(-6f, map.nodes.getValue("WASHROOM").x, 0.01f)
    }

    @Test
    fun `library metadata embedded in a map file does not break validation`() {
        // MapStore.saveToLibrary rides a "meta" object inside the map JSON; the
        // navigation parser must keep ignoring unknown top-level keys.
        val result = MapSchemaTranslator.translate(geminiResponse)
        val withMeta = JSONObject(result.mapJson)
            .put("meta", JSONObject().put("name", "Home ground floor").put("createdAt", 123L))
            .toString()
        val map = IndoorMap(withMeta)
        assertEquals(setOf("LOBBY", "J1", "WASHROOM", "KITCHEN"), map.nodes.keys)
    }

    @Test
    fun `maps cloud function error codes to something the user can act on`() {
        val kind = MapIngestionClient.Companion::failureFor
        // No Firebase code at all = the request never reached the server.
        assertEquals(MapIngestionClient.FailureKind.NETWORK, kind(null))
        assertEquals(MapIngestionClient.FailureKind.NETWORK, kind("UNAVAILABLE"))
        assertEquals(MapIngestionClient.FailureKind.NETWORK, kind("DEADLINE_EXCEEDED"))
        // Daily allowance and OpenAI rate limits both mean "wait, then retry".
        assertEquals(MapIngestionClient.FailureKind.QUOTA, kind("RESOURCE_EXHAUSTED"))
        assertEquals(MapIngestionClient.FailureKind.NOT_SIGNED_IN, kind("UNAUTHENTICATED"))
        assertEquals(MapIngestionClient.FailureKind.HTTP, kind("INTERNAL"))
        assertEquals(MapIngestionClient.FailureKind.HTTP, kind("INVALID_ARGUMENT"))
    }
}
