package com.example.drishya.navigation

import com.example.drishya.navigation.GuidanceEvent.Arrived
import com.example.drishya.navigation.GuidanceEvent.Execute
import com.example.drishya.navigation.GuidanceEvent.GpsLost
import com.example.drishya.navigation.GuidanceEvent.GpsRestored
import com.example.drishya.navigation.GuidanceEvent.OffRoute
import com.example.drishya.navigation.GuidanceEvent.OnTrack
import com.example.drishya.navigation.GuidanceEvent.Prepare
import com.example.drishya.navigation.GuidanceEvent.WrongDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Outdoor guidance, walked fix by fix.
 *
 * These are geometry tests, not sensor tuning: positions are placed by hand at known
 * distances along a known route, with the GPS gaps, sideways error and stray fixes that a
 * real phone produces, and the assertions are about what the walker is told.
 */
class RouteTrackerTest {

    private val origin = Geo.LatLng(28.6000, 77.2000)
    private fun at(east: Double, north: Double) = Geo.offset(origin, east, north)

    /**
     * 200 m north, turn RIGHT, 150 m east, turn LEFT, 100 m north to the destination.
     * Along-route: right turn at 200 m, left turn at 350 m, end at 450 m.
     */
    private val zigzag = WalkingRoute(
        path = listOf(at(0.0, 0.0), at(0.0, 200.0), at(150.0, 200.0), at(150.0, 300.0)),
        maneuvers = listOf(
            Maneuver(ManeuverType.DEPART, at(0.0, 0.0), street = "Janpath"),
            Maneuver(ManeuverType.RIGHT, at(0.0, 200.0), street = "Tolstoy Marg"),
            Maneuver(ManeuverType.LEFT, at(150.0, 200.0), street = "Barakhamba Road")
        ),
        totalDistanceM = 450.0,
        durationSeconds = 350,
        destination = at(150.0, 300.0)
    )

    /** A point [along] metres along [zigzag], [side] metres to the walker's right. */
    private fun onZigzag(along: Double, side: Double = 0.0): Geo.LatLng = when {
        along <= 200.0 -> at(side, along)
        along <= 350.0 -> at(along - 200.0, 200.0 - side)
        else -> at(150.0 + side, 200.0 + (along - 350.0))
    }

    private var clock = 0L

    private fun fix(p: Geo.LatLng, accuracy: Float = 8f, dtMs: Long = 5_000L): RouteTracker.Fix {
        clock += dtMs
        return RouteTracker.Fix(p.lat, p.lng, accuracy, clock)
    }

    /** Walks [tracker] through the given along-route distances, collecting every event. */
    private fun walk(
        tracker: RouteTracker,
        alongs: List<Double>,
        side: Double = 0.0,
        accuracy: Float = 8f
    ): List<GuidanceEvent> =
        alongs.flatMap { tracker.update(fix(onZigzag(it, side), accuracy)) }

    /** Fixes every 6.5 m — 5 s apart at 1.3 m/s, a normal walking pace. */
    private fun steady(from: Double, to: Double): List<Double> =
        generateSequence(from) { it + 6.5 }.takeWhile { it <= to }.toList()

    // ── Turns ──────────────────────────────────────────────────────────────────────

    @Test
    fun `a turn is announced even though no fix lands near the corner`() {
        // The old engine needed a fix within 12 m of the corner. These jump from 20 m
        // before it to 15 m after it, which on a real street happens all the time.
        val tracker = RouteTracker(zigzag)
        val events = walk(tracker, listOf(140.0, 160.0, 180.0, 215.0, 235.0))
        val execute = events.filterIsInstance<Execute>().singleOrNull()
        assertNotNull("the right turn must still be called", execute)
        assertEquals(ManeuverType.RIGHT, execute!!.maneuver.type)
    }

    @Test
    fun `the turn after a skipped corner is still announced`() {
        // The old engine froze on the skipped turn and never spoke again.
        val tracker = RouteTracker(zigzag)
        val events = walk(tracker, listOf(160.0, 180.0, 215.0) + steady(220.0, 380.0))
        val turns = events.filterIsInstance<Execute>().map { it.maneuver.type }
        assertEquals(listOf(ManeuverType.RIGHT, ManeuverType.LEFT), turns)
    }

    @Test
    fun `each turn gets one warning and then one call, in that order`() {
        val tracker = RouteTracker(zigzag)
        val events = walk(tracker, steady(0.0, 240.0))
            .filter { it is Prepare || it is Execute }
        assertEquals(2, events.size)
        val prepare = events[0] as Prepare
        assertEquals(ManeuverType.RIGHT, prepare.maneuver.type)
        assertTrue(
            "warned with walking room left, got ${prepare.distanceM}",
            prepare.distanceM in 20.0..60.0
        )
        assertTrue(events[1] is Execute)
    }

    @Test
    fun `the call to turn comes before the corner, not after it`() {
        val tracker = RouteTracker(zigzag)
        var calledAt: Double? = null
        for (along in steady(100.0, 240.0)) {
            if (tracker.update(fix(onZigzag(along))).any { it is Execute }) {
                calledAt = along; break
            }
        }
        assertNotNull(calledAt)
        assertTrue("turn called at $calledAt m, corner is at 200 m", calledAt!! in 185.0..200.0)
    }

    @Test
    fun `two turns close together are said as one instruction`() {
        val close = WalkingRoute(
            path = listOf(at(0.0, 0.0), at(0.0, 100.0), at(15.0, 100.0), at(15.0, 200.0)),
            maneuvers = listOf(
                Maneuver(ManeuverType.DEPART, at(0.0, 0.0)),
                Maneuver(ManeuverType.RIGHT, at(0.0, 100.0)),
                Maneuver(ManeuverType.LEFT, at(15.0, 100.0))
            ),
            totalDistanceM = 215.0,
            durationSeconds = 170,
            destination = at(15.0, 200.0)
        )
        val tracker = RouteTracker(close)
        val events = generateSequence(0.0) { it + 6.5 }.takeWhile { it <= 140.0 }.flatMap { along ->
            val p = when {
                along <= 100.0 -> at(0.0, along)
                along <= 115.0 -> at(along - 100.0, 100.0)
                else -> at(15.0, 100.0 + (along - 115.0))
            }
            tracker.update(fix(p))
        }.toList()

        val first = events.filterIsInstance<Execute>().first()
        assertEquals(ManeuverType.RIGHT, first.maneuver.type)
        assertEquals(ManeuverType.LEFT, first.then?.type)
        assertTrue(
            "the chained left turn must not get its own warning",
            events.filterIsInstance<Prepare>().none { it.maneuver.type == ManeuverType.LEFT }
        )
    }

    @Test
    fun `straight-on steps are never announced`() {
        val renamed = zigzag.copy(
            maneuvers = zigzag.maneuvers + Maneuver(ManeuverType.STRAIGHT, at(0.0, 100.0))
        )
        val tracker = RouteTracker(renamed)
        val events = walk(tracker, steady(0.0, 190.0))
        assertTrue(events.filterIsInstance<Prepare>().all { it.maneuver.type == ManeuverType.RIGHT })
        assertTrue(events.filterIsInstance<Execute>().all { it.maneuver.type == ManeuverType.RIGHT })
    }

    // ── Arrival ────────────────────────────────────────────────────────────────────

    @Test
    fun `arrival is announced once even with GPS 12 m to the side`() {
        // The old engine needed the user within 5 m of the destination point.
        val tracker = RouteTracker(zigzag)
        val events = walk(tracker, steady(360.0, 446.0), side = 12.0)
        assertEquals(1, events.count { it is Arrived })
    }

    @Test
    fun `arrival is announced when the walker stops just short of the door`() {
        // GPS rarely puts anyone ON the destination point. Here the walker stops 9 m short
        // with the fix 12 m to the side — 15 m from the pin, so a tight radius never fires.
        val tracker = RouteTracker(zigzag)
        val events = walk(tracker, steady(360.0, 438.0) + 441.0, side = 12.0, accuracy = 6f)
        assertEquals(1, events.count { it is Arrived })
    }

    @Test
    fun `the destination is announced as it approaches, with its side`() {
        val tracker = RouteTracker(zigzag.copy(destinationSide = Side.RIGHT))
        val events = walk(tracker, steady(360.0, 430.0))
        val approach = events.filterIsInstance<GuidanceEvent.ApproachingDestination>().singleOrNull()
        assertNotNull(approach)
        assertEquals(Side.RIGHT, approach!!.side)
    }

    @Test
    fun `nothing more is said after arriving`() {
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(400.0, 450.0))
        assertTrue(walk(tracker, listOf(450.0, 450.0, 450.0, 450.0)).isEmpty())
    }

    // ── Leaving the route ──────────────────────────────────────────────────────────

    @Test
    fun `one wild fix does not count as leaving the route`() {
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(0.0, 60.0))
        val events = tracker.update(fix(onZigzag(65.0, side = 70.0))) +
            walk(tracker, steady(70.0, 100.0))
        assertTrue(events.none { it is OffRoute })
    }

    @Test
    fun `a few seconds of bad fixes at one per second is not leaving the route`() {
        // In navigation mode fixes come every second. Multipath off a building can throw
        // four or five in a row sideways; that must not trigger a reroute.
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(0.0, 60.0))
        val events = (1..5).flatMap {
            tracker.update(fix(onZigzag(62.0, side = 45.0), dtMs = 1_000L))
        } + walk(tracker, steady(66.0, 90.0))
        assertTrue(events.none { it is OffRoute })
    }

    @Test
    fun `walking away from the route is reported once`() {
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(0.0, 60.0))
        val events = listOf(20.0, 40.0, 60.0, 80.0, 100.0)
            .flatMap { tracker.update(fix(onZigzag(65.0, side = it))) }
        assertEquals(1, events.count { it is OffRoute })
    }

    @Test
    fun `walking back down the route is caught as the wrong direction`() {
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(0.0, 120.0))
        val events = walk(tracker, listOf(110.0, 100.0, 90.0, 80.0, 70.0, 60.0))
        assertEquals(1, events.count { it is WrongDirection })
    }

    @Test
    fun `setting off the wrong way from the start is caught`() {
        val tracker = RouteTracker(zigzag)
        val events = listOf(0.0, -8.0, -16.0, -24.0, -32.0)
            .flatMap { tracker.update(fix(at(0.0, it))) }
        assertTrue(events.any { it is WrongDirection })
        assertTrue("behind the start is the wrong way, not a new route", events.none { it is OffRoute })
    }

    @Test
    fun `GPS noise along the route is not mistaken for turning back`() {
        val tracker = RouteTracker(zigzag)
        // Forward walk with fixes jittering 8 m back and forth along the street.
        val jittery = steady(0.0, 180.0).mapIndexed { i, a -> if (i % 2 == 0) a + 8.0 else a - 8.0 }
        val events = walk(tracker, jittery)
        assertTrue(events.none { it is WrongDirection })
    }

    // ── Bad GPS ────────────────────────────────────────────────────────────────────

    @Test
    fun `bad fixes neither move guidance on nor raise alarms`() {
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(0.0, 150.0))
        // 80 m accuracy straight across the corner: no turn may be called from these.
        val events = walk(tracker, listOf(190.0, 200.0, 215.0), side = 70.0, accuracy = 80f)
        assertTrue(events.none { it is Execute || it is OffRoute || it is WrongDirection })
    }

    @Test
    fun `losing GPS for a while is said once, and so is getting it back`() {
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(0.0, 50.0))
        val lost = (1..6).flatMap { tracker.update(fix(onZigzag(55.0), accuracy = 90f)) }
        assertEquals(1, lost.count { it is GpsLost })
        val back = tracker.update(fix(onZigzag(70.0)))
        assertEquals(1, back.count { it is GpsRestored })
    }

    // ── Silence on long stretches ──────────────────────────────────────────────────

    @Test
    fun `a long straight stretch gets an occasional reassurance, not a running commentary`() {
        val long = WalkingRoute(
            path = listOf(at(0.0, 0.0), at(0.0, 1000.0), at(50.0, 1000.0)),
            maneuvers = listOf(
                Maneuver(ManeuverType.DEPART, at(0.0, 0.0)),
                Maneuver(ManeuverType.RIGHT, at(0.0, 1000.0))
            ),
            totalDistanceM = 1050.0,
            durationSeconds = 800,
            destination = at(50.0, 1000.0)
        )
        val tracker = RouteTracker(long)
        val times = ArrayList<Long>()
        for (along in generateSequence(0.0) { it + 6.5 }.takeWhile { it <= 900.0 }) {
            if (tracker.update(fix(at(0.0, along))).any { it is OnTrack }) times.add(clock)
        }
        assertTrue("expected some reassurance over ~700 s of walking", times.size >= 2)
        val gaps = times.zipWithNext { a, b -> b - a }
        assertTrue("reassurance came too often: $gaps", gaps.all { it >= 60_000L })
        assertTrue("reassurance overall: ${times.size}", times.size <= 10)
    }

    // ── Progress ───────────────────────────────────────────────────────────────────

    @Test
    fun `remaining distance and next turn count down as the walk goes`() {
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(0.0, 100.0))
        val p = tracker.progress
        assertEquals(450.0 - 97.5, p.remainingM, 3.0)
        assertEquals(ManeuverType.RIGHT, p.nextManeuver?.type)
        assertEquals(200.0 - 97.5, p.distanceToNextM!!, 3.0)
        assertTrue(p.etaSeconds in 200..400)
    }

    @Test
    fun `after the last turn there is no next turn`() {
        val tracker = RouteTracker(zigzag)
        walk(tracker, steady(0.0, 400.0))
        assertNull(tracker.progress.nextManeuver)
    }
}
