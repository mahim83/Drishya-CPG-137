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

    // Derived from the detector's own constants, so tuning the thresholds retunes these
    // tests instead of breaking them. The last round of tuning broke nine at once.
    private val votes = EnvironmentDetector.REQUIRED_VOTES
    private val clearSky = EnvironmentDetector.OUTDOOR_ACCURACY_M - 5f
    private val deepIndoors = EnvironmentDetector.INDOOR_ACCURACY_M + 15f
    private val doorway =
        (EnvironmentDetector.OUTDOOR_ACCURACY_M + EnvironmentDetector.INDOOR_ACCURACY_M) / 2f

    private fun feed(
        times: Int,
        accuracyM: Float,
        satellites: Int = EnvironmentDetector.UNKNOWN_SATELLITES
    ): Environment? {
        var last: Environment? = null
        repeat(times) { detector.noteFix(accuracyM, satellites)?.let { last = it } }
        return last
    }

    @Test
    fun `starts out with no opinion`() {
        assertEquals(Environment.UNKNOWN, detector.environment)
    }

    @Test
    fun `sustained good accuracy means outdoors`() {
        assertEquals(Environment.OUTDOOR, feed(votes, clearSky))
    }

    @Test
    fun `sustained poor accuracy means indoors`() {
        assertEquals(Environment.INDOOR, feed(votes, deepIndoors))
    }

    @Test
    fun `no fix at all counts as indoors`() {
        assertEquals(Environment.INDOOR, feed(votes, EnvironmentDetector.NO_FIX_ACCURACY_M))
    }

    @Test
    fun `one good fix is not enough to switch`() {
        feed(votes, deepIndoors) // settle indoors
        assertNull("a single lucky fix must not flip the mode", detector.noteFix(clearSky))
        assertEquals(Environment.INDOOR, detector.environment)
    }

    @Test
    fun `a run of good fixes broken by a bad one has to start over`() {
        repeat(votes - 1) { detector.noteFix(clearSky) }
        detector.noteFix(deepIndoors) // resets the outdoor tally
        repeat(votes - 1) { assertNull(detector.noteFix(clearSky)) }
        // Only the final consecutive good fix decides.
        assertEquals(Environment.OUTDOOR, detector.noteFix(clearSky))
    }

    @Test
    fun `standing in a doorway does not oscillate`() {
        feed(votes, clearSky) // outdoors
        // Readings in the hysteresis band change nothing, however many arrive.
        repeat(20) { assertNull(detector.noteFix(doorway)) }
        assertEquals(Environment.OUTDOOR, detector.environment)
    }

    @Test
    fun `a change is reported once, not on every fix`() {
        assertEquals(Environment.OUTDOOR, feed(votes, clearSky))
        // Already outdoors: more good fixes are not a new transition to announce.
        repeat(5) { assertNull(detector.noteFix(clearSky)) }
    }

    @Test
    fun `going inside after being outside is detected`() {
        feed(votes, clearSky)
        assertEquals(Environment.INDOOR, feed(votes, deepIndoors))
    }

    // ── The user always wins ──

    @Test
    fun `a manual override freezes automatic switching`() {
        detector.override(Environment.INDOOR)
        assertTrue(detector.isManuallyOverridden)
        repeat(10) { assertNull(detector.noteFix(clearSky)) }
        assertEquals(Environment.INDOOR, detector.environment)
    }

    @Test
    fun `clearing the override resumes detection from a clean slate`() {
        detector.override(Environment.INDOOR)
        detector.clearOverride()
        assertFalse(detector.isManuallyOverridden)
        // Needs a fresh run of evidence; the pre-override tally must not carry over.
        repeat(votes - 1) { assertNull(detector.noteFix(clearSky)) }
        assertEquals(Environment.OUTDOOR, detector.noteFix(clearSky))
    }

    @Test
    fun `reset returns to knowing nothing`() {
        feed(votes, clearSky)
        detector.reset()
        assertEquals(Environment.UNKNOWN, detector.environment)
        assertFalse(detector.isManuallyOverridden)
    }

    // ── Satellites, which are the honest signal ──

    @Test
    fun `seeing satellites means outdoors whatever the accuracy says`() {
        // The field device reported a 20 m fix with ZERO satellites: that position came
        // from WiFi triangulation and could sit a street away. Accuracy alone cannot tell
        // a real fix from a lookup; the constellation can.
        repeat(votes - 1) {
            assertNull(detector.noteFix(deepIndoors, EnvironmentDetector.SATELLITES_MEAN_OUTDOORS))
        }
        assertEquals(
            Environment.OUTDOOR,
            detector.noteFix(deepIndoors, EnvironmentDetector.SATELLITES_MEAN_OUTDOORS)
        )
    }

    @Test
    fun `a confident accuracy figure with no satellites is treated as indoors`() {
        repeat(votes - 1) { assertNull(detector.noteFix(clearSky, 0)) }
        assertEquals(
            "a WiFi fix labelled 20 m is still a WiFi fix",
            Environment.INDOOR,
            detector.noteFix(clearSky, 0)
        )
    }

    @Test
    fun `a partial constellation decides nothing rather than guessing`() {
        feed(votes, clearSky, EnvironmentDetector.SATELLITES_MEAN_OUTDOORS)
        repeat(10) {
            assertNull(detector.noteFix(clearSky, EnvironmentDetector.SATELLITES_MEAN_INDOORS))
        }
        assertEquals(Environment.OUTDOOR, detector.environment)
    }

    @Test
    fun `callers with no GNSS status still fall back to accuracy`() {
        assertEquals(
            Environment.OUTDOOR,
            feed(votes, clearSky, EnvironmentDetector.UNKNOWN_SATELLITES)
        )
    }
}
