package com.example.drishya.navigation

import kotlin.math.PI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM tests for the closed-loop router state machine: leg instructions, turn
 * confirmation, wrong-way/veer corrections, σ/LOST behavior, OCR recalibration
 * (fast-forward, replan, stride calibration) and heading continuity across goals.
 *
 * Headings: 0 = map +Y ("forward"), +PI/2 = facing +X (right), -PI/2 = facing -X (left).
 */
class IndoorRouterTest {

    private lateinit var router: IndoorRouter
    private var fakeTime = 100_000L

    private val LEFT = (-PI / 2).toFloat()
    private val RIGHT = (PI / 2).toFloat()

    @Before
    fun setUp() {
        router = IndoorRouter(IndoorMap(TEST_MAP_JSON))
        router.clock = { fakeTime }
        fakeTime = 100_000L
    }

    /** One physical step (heading captured at the step) followed by the guidance tick,
     * exactly like the production flow StepDetector → recordStep → processIndoorStep. */
    private fun step(heading: Float, stride: Float = 0.5f): IndoorGuidance {
        router.recordStep(stride, heading)
        return router.getGuidance()
    }

    /** Walks forward (heading 0) until the given instruction prefix appears. */
    private fun walkForwardUntil(prefix: String, maxSteps: Int = 40): IndoorGuidance {
        repeat(maxSteps) {
            val g = step(0f)
            if (g.instructionText.startsWith(prefix)) return g
        }
        throw AssertionError("Never reached instruction starting with '$prefix'")
    }

    // ── Saying less: the countdown is spoken at milestones, not every meter ──

    @Test
    fun `the countdown along a leg is spoken only at its milestones`() {
        // Field log: "Walk 4 meters… 3… 2… 1 meter" with three of them inside one second —
        // hand movement counted as steps, and every changed number was read aloud, each
        // one shutting the microphone. The text stays exact; only milestones are spoken.
        router.setGoal("WASHROOM") // "Walk 5 meters forward", spoken on entry
        val spoken = ArrayList<String>()
        val silent = ArrayList<String>()
        var last = router.getGuidance().instructionText
        repeat(8) {
            val g = step(0f)
            // Only CHANGED lines can be spoken (NavigationEngine never repeats a line).
            if (g.instructionText != last && g.instructionText.startsWith("Walk")) {
                if (g.worthSpeaking) spoken.add(g.instructionText) else silent.add(g.instructionText)
            }
            last = g.instructionText
        }
        assertEquals(listOf("Walk 2 meters forward"), spoken)
        assertTrue("4 and 3 meters must stay silent: $silent", silent.any { it.startsWith("Walk 4") })
    }

    @Test
    fun `countdown milestones are halfway on a long leg and two meters out`() {
        // entry 10 m: halfway (5) and 2 m are spoken; nothing else.
        assertFalse(IndoorRouter.countdownWorthSpeaking(entryDist = 10, previousDist = 10, newDist = 9))
        assertTrue(IndoorRouter.countdownWorthSpeaking(entryDist = 10, previousDist = 6, newDist = 5))
        assertFalse(IndoorRouter.countdownWorthSpeaking(entryDist = 10, previousDist = 5, newDist = 4))
        assertTrue(IndoorRouter.countdownWorthSpeaking(entryDist = 10, previousDist = 3, newDist = 2))
        assertFalse(IndoorRouter.countdownWorthSpeaking(entryDist = 10, previousDist = 2, newDist = 1))
        // A burst of miscounted steps jumping past a milestone still speaks once.
        assertTrue(IndoorRouter.countdownWorthSpeaking(entryDist = 10, previousDist = 7, newDist = 4))
        // Short legs: the entry announcement already gave the distance.
        assertFalse(IndoorRouter.countdownWorthSpeaking(entryDist = 3, previousDist = 3, newDist = 2))
        assertFalse(IndoorRouter.countdownWorthSpeaking(entryDist = 5, previousDist = 5, newDist = 4))
    }

    // ── Instructions & the 3m-not-4m regression ──

    @Test
    fun `first instruction merges collinear corridor legs into one run`() {
        router.setGoal("WASHROOM")
        assertEquals("Walk 5 meters forward", router.getGuidance().instructionText)
    }

    @Test
    fun `turn announcement measures the exact mapped distance`() {
        // Regression: leftover distance from the previous leg used to become a diagonal
        // residual, and ceil() rounded the mapped 3m leg up to "4 meters".
        router.setGoal("WASHROOM")
        val g = walkForwardUntil("Turn left")
        assertEquals("Turn left. 3 meters to Washroom", g.instructionText)
    }

    // ── Closed loop: turn confirmation ──

    @Test
    fun `steps without turning do not advance position after a turn instruction`() {
        router.setGoal("WASHROOM")
        walkForwardUntil("Turn left")
        val xBefore = router.currentX
        val yBefore = router.currentY
        router.recordStep(0.5f, 0f) // still facing the corridor, not the washroom leg
        assertEquals(xBefore, router.currentX, 0.001f)
        assertEquals(yBefore, router.currentY, 0.001f)
    }

    @Test
    fun `turn confirmed by heading resumes progress and reaches arrival`() {
        router.setGoal("WASHROOM")
        walkForwardUntil("Turn left")
        var arrived: IndoorGuidance? = null
        for (i in 0 until 10) {
            val g = step(LEFT)
            if (g.hasArrived) {
                arrived = g
                break
            }
        }
        assertNotNull("Expected arrival after walking the confirmed turn", arrived)
        assertEquals("Arrived at Washroom", arrived!!.instructionText)
    }

    @Test
    fun `walking straight past an announced turn warns after the reaction window`() {
        // Field bug: heading 90° off (straight past a left turn) sat inside the old
        // wrong-way dead zone (>120° only) and produced no warning at all.
        router.setGoal("WASHROOM")
        walkForwardUntil("Turn left")
        fakeTime += 3_000 // instruction finished speaking; user had time to react
        router.recordStep(0.5f, 0f)
        router.recordStep(0.5f, 0f)
        router.recordStep(0.5f, 0f)
        val g = router.getGuidance()
        assertTrue("Expected urgent missed-turn warning, got: ${g.instructionText}", g.urgent)
        // One consistent correction sentence: you are wrong, and here is the way from here
        // (including how far), so the user never has to wait for the next progress tick.
        assertEquals("Wrong way. Turn left, then walk 3 meters.", g.instructionText)
    }

    @Test
    fun `no correction while the turn instruction is still being spoken`() {
        // Field-reported oversensitivity: the warning used to fire on the 2 steps a
        // walker naturally takes WHILE the ~2.5s turn instruction is still playing,
        // cutting it off mid-sentence to scold them.
        router.setGoal("WASHROOM")
        val turnLine = walkForwardUntil("Turn left").instructionText
        router.recordStep(0.5f, 0f) // still inside the reaction window
        router.recordStep(0.5f, 0f)
        val g = router.getGuidance()
        assertTrue("Expected calm guidance, got urgent: ${g.instructionText}", !g.urgent)
        assertEquals(turnLine, g.instructionText)
    }

    @Test
    fun `the turn-confirming step is not counted as forward progress`() {
        // Field bug: the pivot step that confirms a turn advanced a full stride, which
        // (with the waypoint snap) teleported the estimate ~2m toward the destination.
        router.setGoal("WASHROOM")
        walkForwardUntil("Turn left") // estimate now snapped to the junction (0, 5)
        router.recordStep(0.5f, LEFT) // pivot-completing step: confirms, must not move
        assertEquals(0f, router.currentX, 0.001f)
        assertEquals(5f, router.currentY, 0.001f)
        // The NEXT step is real walking and must advance normally.
        router.recordStep(0.5f, LEFT)
        assertEquals(-0.5f, router.currentX, 0.001f)
    }

    @Test
    fun `turning the wrong way triggers an urgent correction`() {
        router.setGoal("WASHROOM")
        walkForwardUntil("Turn left")
        fakeTime += 3_000 // past the reaction window
        router.recordStep(0.5f, RIGHT)
        router.recordStep(0.5f, RIGHT)
        router.recordStep(0.5f, RIGHT)
        val g = router.getGuidance()
        assertTrue("Expected urgent correction, got: ${g.instructionText}", g.urgent)
        assertEquals("Wrong way. Turn around, then walk 3 meters.", g.instructionText)
    }

    @Test
    fun `unconfirmed turn re-prompts once then goes lost`() {
        router.setGoal("WASHROOM")
        val turnLine = walkForwardUntil("Turn left").instructionText

        fakeTime += 8_100
        val reprompt = router.getGuidance()
        assertTrue(reprompt.urgent)
        assertEquals(turnLine, reprompt.instructionText)

        fakeTime += 8_100
        val lost = router.getGuidance()
        assertTrue(lost.urgent)
        assertTrue(router.isLost())
        assertTrue(lost.instructionText.startsWith("Stop. I've lost track of where you are"))
    }

    // ── Closed loop: veer + LOST on a straight leg ──

    @Test
    fun `sustained off-heading steps produce a veer correction without moving position`() {
        router.setGoal("WASHROOM")
        repeat(4) { router.recordStep(0.5f, 1.2f) } // ~69° off the corridor
        val g = router.getGuidance()
        assertTrue(g.urgent)
        assertEquals("Wrong way. Turn slightly left, then walk 5 meters.", g.instructionText)
        assertEquals(0f, router.currentX, 0.001f)
        assertEquals(0f, router.currentY, 0.001f)
    }

    @Test
    fun `accumulated misaligned walking escalates to lost`() {
        router.setGoal("WASHROOM")
        repeat(8) { router.recordStep(0.5f, 1.2f) } // σ: 1.0 + 8 misaligned × 0.5 = 5.0 > 4.0
        assertTrue(router.isLost())
        val g = router.getGuidance()
        assertTrue(g.urgent)
        assertTrue(g.instructionText.startsWith("Stop. I've lost track of where you are"))
        // Steps while lost must not move the estimate.
        router.recordStep(0.5f, 0f)
        assertEquals(0f, router.currentY, 0.001f)
    }

    @Test
    fun `lost replan starts from where the user actually wandered to`() {
        // The user walks 4m EAST (fully off-route) and gets lost. The official estimate
        // freezes at the lobby, but the shadow estimate dead-reckons the detour — so
        // asking for the destination again must replan from (4, 0), not from (0, 0),
        // giving correct distances from where they really stand.
        router.setGoal("WASHROOM")
        repeat(8) { router.recordStep(0.5f, RIGHT) } // 8 × 0.5m due east
        assertTrue(router.isLost())

        router.setGoal("WASHROOM") // what the engine does when a lost user re-speaks the goal
        assertFalse(router.isLost())
        assertEquals(4f, router.currentX, 0.01f)
        assertEquals(0f, router.currentY, 0.01f)
        // Nearest graph node to (4,0) is the Drawing Room — route goes back via its
        // junction: diagonal to J3 (5m) + corridor (2m) + washroom leg (3m).
        assertEquals("WASHROOM", router.finalDestinationId())
        assertEquals(10f, router.remainingDistance()!!, 0.1f)
    }

    // ── OCR recalibration ──

    @Test
    fun `ocr fix while lost replans the route from the landmark`() {
        router.setGoal("WASHROOM")
        repeat(8) { router.recordStep(0.5f, 1.2f) }
        assertTrue(router.isLost())

        router.recalibratePosition("JUNCTION_Y3")
        assertFalse(router.isLost())
        assertEquals("WASHROOM", router.finalDestinationId())
        assertEquals(0f, router.currentX, 0.001f)
        assertEquals(3f, router.currentY, 0.001f)
    }

    @Test
    fun `ocr fix off the planned route replans to the same goal`() {
        router.setGoal("STAIRS")
        router.recalibratePosition("WASHROOM") // not on the LOBBY→STAIRS corridor path
        assertEquals("STAIRS", router.finalDestinationId())
        assertFalse(router.isLost())
        // Snapped to the approach point 1.2m before the washroom along its corridor edge.
        assertEquals(-1.8f, router.currentX, 0.01f)
        assertEquals(5f, router.currentY, 0.01f)
        assertEquals(10.8f, router.remainingDistance()!!, 0.05f)
    }

    @Test
    fun `ocr fix on the planned route fast-forwards progress`() {
        router.setGoal("STAIRS")
        router.recalibratePosition("JUNCTION_Y8")
        val g = router.getGuidance()
        assertEquals("Walk 2 meters forward", g.instructionText)
    }

    @Test
    fun `ocr fix measures stride length from the distance actually walked`() {
        var calibrated: Float? = null
        router.onStrideCalibrated = { calibrated = it }
        router.setGoal("WASHROOM")
        // The estimate advances 0.5 m per step and lands at (0, 2); the sign says the user
        // is really at (0, 3). What matters is the walk from the last TRUE position — the
        // anchor at (0, 0) — so 3 m over 4 steps.
        repeat(4) { step(0f) }
        router.recalibratePosition("JUNCTION_Y3")
        assertNotNull(calibrated)
        assertEquals(0.75f, calibrated!!, 0.01f)
    }

    @Test
    fun `stride is still measured when the position estimate was exactly right`() {
        // The discriminating case. Measuring the estimate's ERROR gives zero here and
        // throws the sample away, so a perfectly-tracking user could never calibrate —
        // yet this is the walk whose stride we know most precisely.
        var calibrated: Float? = null
        router.onStrideCalibrated = { calibrated = it }
        router.setGoal("WASHROOM")
        repeat(6) { step(0f) } // estimate at (0, 3) — dead on
        router.recalibratePosition("JUNCTION_Y3") // truth: (0, 3), 3 m over 6 steps
        assertNotNull(calibrated)
        assertEquals(0.5f, calibrated!!, 0.01f)
    }

    @Test
    fun `stride is measured from the previous fix, not from the session anchor`() {
        val samples = mutableListOf<Float>()
        router.onStrideCalibrated = { samples.add(it) }
        router.setGoal("STAIRS") // straight corridor: every junction is on the route
        repeat(6) { step(0f) }
        router.recalibratePosition("JUNCTION_Y3") // (0,3): 3 m over 6 steps = 0.5
        // The fix snapped the estimate onto the junction, so the first step here has
        // nowhere to advance and is not counted — five of these six are. Measuring the
        // estimate's error would report ~0.5 again; the user in fact covered the 5 m
        // from the last sign.
        repeat(6) { step(0f) }
        router.recalibratePosition("JUNCTION_Y8") // (0,8): 5 m over 5 counted steps = 1.0
        assertEquals(listOf(0.5f, 1.0f), samples.map { kotlin.math.round(it * 100) / 100f })
    }

    // ── Heading continuity across chained goals ──

    @Test
    fun `chained goal announces first turn from where the user actually faces`() {
        router.setGoal("WASHROOM")
        walkForwardUntil("Turn left")
        for (i in 0 until 10) {
            if (step(LEFT).hasArrived) break
        }
        router.markArrived()

        // The user is still facing the washroom (-X). The corridor is behind them.
        router.headingProvider = { LEFT }
        router.setGoal("STAIRS")
        val g = router.getGuidance()
        assertEquals("Turn around. 3 meters", g.instructionText)
    }
}
