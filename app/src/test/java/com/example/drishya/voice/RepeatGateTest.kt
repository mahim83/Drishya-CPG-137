package com.example.drishya.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Course corrections are evaluated on every footstep. Without a gate a user who had gone the
 * wrong way heard the entire correction re-read roughly twice a second — reported from the
 * field as speech that never stops and never lets you get a word in.
 *
 * The interesting cases are the ones where suppression would be WRONG.
 */
class RepeatGateTest {

    private var now = 0L
    private val gate = RepeatGate(quietPeriodMs = 8_000L) { now }

    @Test
    fun `the first correction is spoken immediately`() {
        assertTrue(gate.allow("Wrong way. Turn left, then walk 3 meters."))
    }

    @Test
    fun `the same correction is not repeated on every step`() {
        assertTrue(gate.allow("Wrong way. Turn left."))
        // Five more footsteps, half a second apart.
        repeat(5) {
            now += 500
            assertFalse("this is what made it unusable", gate.allow("Wrong way. Turn left."))
        }
    }

    @Test
    fun `changed advice is never held back`() {
        // The failure mode worth guarding against: suppressing by category would silence
        // the correction the user actually needs.
        assertTrue(gate.allow("Wrong way. Turn left."))
        now += 500
        assertTrue(
            "a different turn is new information",
            gate.allow("Wrong way. Turn right.")
        )
    }

    @Test
    fun `the same correction returns once the quiet period passes`() {
        assertTrue(gate.allow("Wrong way. Turn left."))
        now += 8_000
        assertTrue("still going wrong, and still worth saying", gate.allow("Wrong way. Turn left."))
    }

    @Test
    fun `getting back on route lets the next correction land at once`() {
        assertTrue(gate.allow("Wrong way. Turn left."))
        gate.reset() // user is back on the route
        now += 100
        assertTrue(
            "a fresh mistake must not wait out the previous cooldown",
            gate.allow("Wrong way. Turn left.")
        )
    }

    @Test
    fun `alternating advice is not throttled by the other one`() {
        assertTrue(gate.allow("Turn left."))
        now += 200
        assertTrue(gate.allow("Turn right."))
        now += 200
        assertTrue(gate.allow("Turn left."))
    }
}
