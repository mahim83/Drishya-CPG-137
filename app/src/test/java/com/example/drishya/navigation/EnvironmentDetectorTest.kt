package com.example.drishya.navigation

import com.example.drishya.navigation.EnvironmentDetector.Environment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Switching mode changes which engine is guiding a blind user, so the interesting cases are
 * not the clean ones — they are the doorway, the single bad fix, and the user disagreeing.
 */
class EnvironmentDetectorTest {

    private val detector = EnvironmentDetector()

    private fun feed(times: Int, accuracyM: Float): Environment? {
        var last: Environment? = null
        repeat(times) { detector.noteFix(accuracyM)?.let { last = it } }
        return last
    }

    @Test
    fun `starts out with no opinion`() {
        assertEquals(Environment.UNKNOWN, detector.environment)
    }

    @Test
    fun `sustained good accuracy means outdoors`() {
        assertEquals(Environment.OUTDOOR, feed(3, 8f))
    }

    @Test
    fun `sustained poor accuracy means indoors`() {
        assertEquals(Environment.INDOOR, feed(3, 60f))
    }

    @Test
    fun `no fix at all counts as indoors`() {
        assertEquals(Environment.INDOOR, feed(3, EnvironmentDetector.NO_FIX_ACCURACY_M))
    }

    @Test
    fun `one good fix is not enough to switch`() {
        feed(3, 60f) // settle indoors
        assertNull("a single lucky fix must not flip the mode", detector.noteFix(5f))
        assertEquals(Environment.INDOOR, detector.environment)
    }

    @Test
    fun `a run of good fixes broken by a bad one has to start over`() {
        detector.noteFix(5f)
        detector.noteFix(5f)
        detector.noteFix(60f) // resets the outdoor tally
        assertNull(detector.noteFix(5f))
        assertNull(detector.noteFix(5f))
        // Only the third consecutive good fix decides.
        assertEquals(Environment.OUTDOOR, detector.noteFix(5f))
    }

    @Test
    fun `standing in a doorway does not oscillate`() {
        feed(3, 8f) // outdoors
        // Readings in the hysteresis band change nothing, however many arrive.
        repeat(20) { assertNull(detector.noteFix(30f)) }
        assertEquals(Environment.OUTDOOR, detector.environment)
    }

    @Test
    fun `a change is reported once, not on every fix`() {
        assertEquals(Environment.OUTDOOR, feed(3, 8f))
        // Already outdoors: more good fixes are not a new transition to announce.
        repeat(5) { assertNull(detector.noteFix(8f)) }
    }

    @Test
    fun `going inside after being outside is detected`() {
        feed(3, 8f)
        assertEquals(Environment.INDOOR, feed(3, 80f))
    }

    // ── The user always wins ──

    @Test
    fun `a manual override freezes automatic switching`() {
        detector.override(Environment.INDOOR)
        assertTrue(detector.isManuallyOverridden)
        repeat(10) { assertNull(detector.noteFix(4f)) }
        assertEquals(Environment.INDOOR, detector.environment)
    }

    @Test
    fun `clearing the override resumes detection from a clean slate`() {
        detector.override(Environment.INDOOR)
        detector.clearOverride()
        assertFalse(detector.isManuallyOverridden)
        // Needs a fresh run of evidence; the pre-override tally must not carry over.
        assertNull(detector.noteFix(4f))
        assertNull(detector.noteFix(4f))
        assertEquals(Environment.OUTDOOR, detector.noteFix(4f))
    }

    @Test
    fun `reset returns to knowing nothing`() {
        feed(3, 8f)
        detector.reset()
        assertEquals(Environment.UNKNOWN, detector.environment)
        assertFalse(detector.isManuallyOverridden)
    }
}
