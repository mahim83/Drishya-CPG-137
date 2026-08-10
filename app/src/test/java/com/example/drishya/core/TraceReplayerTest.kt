package com.example.drishya.core

import com.example.drishya.navigation.IndoorMap
import com.example.drishya.navigation.IndoorRouter
import com.example.drishya.navigation.TEST_MAP_JSON
import kotlin.math.PI
import kotlin.math.sin
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays a JSONL sensor trace (the format TraceRecorder writes on-device) through the
 * REAL pipeline — StepDetectionCore → IndoorRouter — and reports where the position
 * estimate ended up. This is the harness that turns recorded building walks into
 * permanent regression tests; here it runs against a synthetic trace until a real
 * corpus is collected.
 */
class TraceReplayer(private val router: IndoorRouter) {

    private val core = StepDetectionCore()
    private var currentHeading = 0f
    var stepsEmitted = 0
        private set

    fun replayLine(line: String) {
        if (line.isBlank()) return
        val obj = JSONObject(line)
        val t = obj.getLong("t")
        when (obj.getString("k")) {
            "a" -> {
                val x = obj.getDouble("x")
                val y = obj.getDouble("y")
                val z = obj.getDouble("z")
                val magnitude = Math.sqrt(x * x + y * y + z * z).toFloat()
                val emitted = core.processSample(t, magnitude)
                repeat(emitted) {
                    stepsEmitted++
                    router.recordStep(REPLAY_STRIDE_M, currentHeading)
                    router.getGuidance()
                }
            }
            "h" -> currentHeading = obj.getDouble("v").toFloat()
            "goal" -> {
                router.setGoal(obj.getString("g"))
                router.getGuidance()
            }
            "fix" -> router.recalibratePosition(obj.getString("node"))
            // "s" lines (on-device emitted steps) are cross-check data, not replay input.
        }
    }

    companion object {
        const val REPLAY_STRIDE_M = 0.6f
    }
}

class TraceReplayerTest {

    /** Builds a synthetic trace: set goal WASHROOM, then walk straight (heading 0). */
    private fun syntheticWalkTrace(seconds: Double): List<String> {
        val lines = mutableListOf("""{"t":0,"k":"goal","g":"WASHROOM"}""")
        val n = (seconds * 50).toInt()
        for (i in 0 until n) {
            val t = 100 + i * 20L
            // Vertical bounce of walking on top of gravity, as the accelerometer sees it.
            val mag = 9.81 + 1.5 * sin(2 * PI * 1.8 * (i * 0.02))
            lines.add("""{"t":$t,"k":"a","x":0.0,"y":0.0,"z":$mag}""")
        }
        return lines
    }

    @Test
    fun `replayed walk advances the router along the corridor`() {
        val router = IndoorRouter(IndoorMap(TEST_MAP_JSON))
        val replayer = TraceReplayer(router)

        syntheticWalkTrace(10.0).forEach { replayer.replayLine(it) }

        assertTrue("Replay should have emitted steps", replayer.stepsEmitted >= 10)
        // ~14+ steps × 0.6m walked straight up the corridor: the estimate must have
        // progressed well past the first junction (y=3) and stopped advancing at the
        // washroom turn (y=5), because the trace never turns left.
        assertTrue(
            "Router should be between the junctions, was y=${router.currentY}",
            router.currentY in 3.0f..5.0f
        )
        assertTrue("Position must stay on the corridor", router.currentX in -0.01f..0.01f)
    }

    @Test
    fun `replayed ocr fix snaps the estimate`() {
        val router = IndoorRouter(IndoorMap(TEST_MAP_JSON))
        val replayer = TraceReplayer(router)

        replayer.replayLine("""{"t":0,"k":"goal","g":"WASHROOM"}""")
        replayer.replayLine("""{"t":10,"k":"fix","node":"JUNCTION_Y3"}""")

        assertTrue("Fix should snap Y to the junction", router.currentY in 2.9f..3.1f)
    }
}
