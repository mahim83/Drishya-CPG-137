package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Outdoor turn instructions are only as good as the heading behind them: telling a blind
 * pedestrian to "turn left" when they are facing the other way sends them into traffic.
 * These pin the fusion rule and the angle maths that decide which side a turn is on.
 */
class OutdoorHeadingTest {

    private var now = 1_000_000L
    private val heading = OutdoorHeading { now }

    // ── Source selection ──

    @Test
    fun `nothing known reports no heading rather than guessing`() {
        assertNull(heading.current())
    }

    @Test
    fun `walking properly trusts GPS course over the compass`() {
        heading.noteCompass(90f)                       // compass says east
        heading.noteGpsBearing(180f, speedMps = 1.5f)  // but they're moving south
        val fix = heading.current()!!
        assertEquals(OutdoorHeading.Source.GPS, fix.source)
        assertEquals(180f, fix.degrees, 0.5f)
        assertTrue(fix.trustworthy)
    }

    @Test
    fun `standing still falls back to the compass`() {
        heading.noteCompass(90f)
        heading.noteGpsBearing(180f, speedMps = 0.1f) // too slow to mean anything
        val fix = heading.current()!!
        assertEquals(OutdoorHeading.Source.COMPASS, fix.source)
        assertEquals(90f, fix.degrees, 0.5f)
    }

    @Test
    fun `a crawl between the thresholds blends instead of snapping`() {
        heading.noteCompass(0f)
        heading.noteGpsBearing(90f, speedMps = 0.9f) // mid-band
        val fix = heading.current()!!
        assertEquals(OutdoorHeading.Source.FUSED, fix.source)
        // Between the two, not equal to either — the point of cross-fading.
        assertTrue("expected a blend, got ${fix.degrees}", fix.degrees > 5f && fix.degrees < 85f)
    }

    @Test
    fun `a stale compass reading is not reported`() {
        heading.noteCompass(90f)
        now += 30_000L
        assertNull(heading.current())
    }

    @Test
    fun `GPS bearing below walking speed is never recorded`() {
        heading.noteGpsBearing(270f, speedMps = 0.2f)
        assertNull("a stationary GPS course is noise", heading.current())
    }

    // ── Angle maths ──

    @Test
    fun `relative angle takes the short way around the compass`() {
        // Facing 350, target 10: that's 20 to the RIGHT, not 340 to the left.
        assertEquals(20f, OutdoorHeading.relativeAngle(350f, 10f), 0.01f)
        assertEquals(-20f, OutdoorHeading.relativeAngle(10f, 350f), 0.01f)
    }

    @Test
    fun `blending across the zero wrap does not swing to the opposite side`() {
        // 350 and 10 average to 0 (north), never 180 (south).
        val blended = OutdoorHeading.blend(350f, 10f, 0.5f)
        val offNorth = kotlin.math.abs(OutdoorHeading.relativeAngle(blended, 0f))
        assertTrue("expected ~north, got $blended", offNorth < 1f)
    }

    @Test
    fun `negative and over-360 headings normalize`() {
        assertEquals(350f, OutdoorHeading.normalize(-10f), 0.01f)
        assertEquals(10f, OutdoorHeading.normalize(370f), 0.01f)
    }

    @Test
    fun `bearing between coordinates points the right way`() {
        // Due north: same longitude, higher latitude.
        assertEquals(0f, OutdoorHeading.bearingBetween(28.60, 77.20, 28.61, 77.20), 1f)
        // Due east: same latitude, higher longitude.
        assertEquals(90f, OutdoorHeading.bearingBetween(28.60, 77.20, 28.60, 77.21), 1f)
    }

    // ── Spoken output ──

    @Test
    fun `turn wording is coarse enough to act on`() {
        assertEquals("straight ahead", OutdoorHeading.describeTurn(5f))
        assertEquals("slightly right", OutdoorHeading.describeTurn(30f))
        assertEquals("on your right", OutdoorHeading.describeTurn(80f))
        assertEquals("sharp right", OutdoorHeading.describeTurn(130f))
        assertEquals("behind you", OutdoorHeading.describeTurn(170f))
        assertEquals("on your left", OutdoorHeading.describeTurn(-80f))
    }

    @Test
    fun `turn direction is computed from where the user actually faces`() {
        heading.noteGpsBearing(0f, speedMps = 1.5f) // facing north
        assertEquals("on your right", heading.turnTowards(90f))  // target east
        assertEquals("on your left", heading.turnTowards(270f))  // target west
        assertEquals("straight ahead", heading.turnTowards(5f))
    }

    @Test
    fun `no side is claimed when the heading cannot be trusted`() {
        // Only a stale-ish lone GPS reading, user now stopped: not good enough to
        // tell someone which way to step.
        heading.noteGpsBearing(0f, speedMps = 1.5f)
        heading.noteGpsBearing(0f, speedMps = 0.1f) // stopped; no compass available
        val fix = heading.current()
        assertNotNull(fix)
        assertFalse(fix!!.trustworthy)
        assertNull("must not assert a direction it can't back up", heading.turnTowards(90f))
    }

    @Test
    fun `compass points read as words`() {
        assertEquals("north", OutdoorHeading.compassPoint(0f))
        assertEquals("east", OutdoorHeading.compassPoint(90f))
        assertEquals("south-west", OutdoorHeading.compassPoint(225f))
        assertEquals("north", OutdoorHeading.compassPoint(359f))
    }

    @Test
    fun `reset clears everything`() {
        heading.noteCompass(90f)
        heading.reset()
        assertNull(heading.current())
    }
}
