package com.example.drishya.core

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Validates the extracted step-detection algorithm against synthetic accelerometer
 * signals — walking bursts, stationary tremor, isolated jolts. These are the same
 * checks a recorded-trace corpus will run once real building walks are collected.
 */
class StepDetectionCoreTest {

    private val SAMPLE_INTERVAL_MS = 20L // 50 Hz, same as SENSOR_DELAY_GAME

    /** Feeds a magnitude series at 50Hz and returns total emitted steps. */
    private fun run(core: StepDetectionCore, magnitudes: List<Float>, startMs: Long = 0L): Int {
        var steps = 0
        magnitudes.forEachIndexed { i, m ->
            steps += core.processSample(startMs + i * SAMPLE_INTERVAL_MS, m)
        }
        return steps
    }

    /** Synthetic walking: gravity + sinusoid at [cadenceHz] with [amplitude] m/s². */
    private fun walkingSignal(seconds: Double, cadenceHz: Double = 1.8, amplitude: Double = 1.5): List<Float> {
        val n = (seconds * 50).toInt()
        return List(n) { i ->
            val t = i * 0.02
            (9.81 + amplitude * sin(2 * PI * cadenceHz * t)).toFloat()
        }
    }

    @Test
    fun `detects a plausible step count for steady walking`() {
        val core = StepDetectionCore()
        // 10s at 1.8 steps/sec ≈ 18 physical steps; allow margin for warmup + rhythm hold.
        val steps = run(core, walkingSignal(10.0))
        assertTrue("Expected 12..20 steps, got $steps", steps in 12..20)
    }

    @Test
    fun `stationary hand tremor produces zero steps`() {
        val core = StepDetectionCore()
        val rng = Random(42)
        val tremor = List(500) { (9.81 + rng.nextDouble(-0.15, 0.15)).toFloat() }
        assertEquals(0, run(core, tremor))
    }

    @Test
    fun `a single jolt is never counted as a step`() {
        val core = StepDetectionCore()
        // Flat signal, one sharp spike (phone lifted/tilted), flat again.
        val signal = List(200) { 9.81f } +
                listOf(12.5f, 13.0f, 12.0f, 10.5f) +
                List(200) { 9.81f }
        assertEquals(0, run(core, signal))
    }

    @Test
    fun `walking resumed after a pause is detected in both bursts`() {
        val core = StepDetectionCore()
        val burst1 = run(core, walkingSignal(6.0))
        // 4s standstill, then walk again (timestamps continue monotonically).
        val pause = run(core, List(200) { 9.81f }, startMs = 6_000L)
        val burst2 = run(core, walkingSignal(6.0), startMs = 10_000L)
        assertTrue("First burst should detect steps, got $burst1", burst1 >= 6)
        assertEquals(0, pause)
        assertTrue("Second burst should detect steps, got $burst2", burst2 >= 6)
    }

    @Test
    fun `slow shuffle below cadence floor is rejected`() {
        val core = StepDetectionCore()
        // 0.4 Hz "steps" → 2500ms apart, beyond MAX_STEP_INTERVAL: every candidate is
        // an isolated first step that never gets rhythm confirmation.
        val steps = run(core, walkingSignal(10.0, cadenceHz = 0.4, amplitude = 1.5))
        assertEquals(0, steps)
    }
}
