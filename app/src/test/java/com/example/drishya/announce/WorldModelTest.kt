package com.example.drishya.announce

import com.example.drishya.vision.DetectionResult
import com.example.drishya.vision.FaceSighting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldModelTest {

    // Non-zero epoch: internal "last seen" state initializes to 0, and a clock starting
    // at 0 would make "never happened" indistinguishable from "happened just now".
    private var now = 1_000_000L
    private val world = WorldModel { now }

    private fun obstacle(label: String, distance: Float, offset: Float = 0f) =
        DetectionResult(label = label, confidence = 0.9f, relativeDistance = distance, horizontalOffset = offset)

    @Test
    fun `closing speed and time to contact derived from distance history`() {
        world.noteObstacle(obstacle("person", 3.0f))
        now += 1000L
        world.noteObstacle(obstacle("person", 2.4f))

        val hazard = world.hazards(now).single()
        assertEquals(0.6f, hazard.closingSpeedMps, 0.05f)
        assertEquals(2.4f / 0.6f, hazard.timeToContactS, 0.3f)
    }

    @Test
    fun `single sample has unknown closing speed and infinite ttc`() {
        world.noteObstacle(obstacle("chair", 1.0f))
        val hazard = world.hazards(now).single()
        assertEquals(0f, hazard.closingSpeedMps, 0.001f)
        assertTrue(hazard.timeToContactS == Float.POSITIVE_INFINITY)
    }

    @Test
    fun `retreating obstacle never reports negative closing speed`() {
        world.noteObstacle(obstacle("chair", 1.0f))
        now += 1000L
        world.noteObstacle(obstacle("chair", 2.0f))
        val hazard = world.hazards(now).single()
        assertEquals(0f, hazard.closingSpeedMps, 0.001f)
    }

    @Test
    fun `stale tracks are dropped`() {
        world.noteObstacle(obstacle("chair", 1.0f))
        now += 2600L // past STALE_MS
        assertTrue(world.hazards(now).isEmpty())
    }

    @Test
    fun `in path decided by horizontal offset`() {
        world.noteObstacle(obstacle("chair", 1.0f, offset = 0.2f))
        world.noteObstacle(obstacle("person", 1.0f, offset = 0.8f))
        val byLabel = world.hazards(now).associateBy { it.label }
        assertTrue(byLabel.getValue("chair").inPath)
        assertFalse(byLabel.getValue("person").inPath)
    }

    @Test
    fun `moving only while steps are recent`() {
        assertFalse(world.isMoving(now))
        world.noteStep()
        assertTrue(world.isMoving(now + 2000))
        assertFalse(world.isMoving(now + 3000))
    }

    @Test
    fun `faces go stale`() {
        world.noteFaces(listOf(FaceSighting("Rahul", 0.9f, 2.0f, approaching = false, trackId = 1)))
        assertTrue(world.namedFaceFresh(now))
        now += 7000L
        assertFalse(world.namedFaceFresh(now))
        assertTrue(world.faces(now).isEmpty())
    }
}
