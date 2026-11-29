package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Snapping a GPS fix onto the planned path. Everything the outdoor guidance says — how far
 * to the next turn, whether the user has left the route — is measured from this snap, so a
 * wrong answer here mis-times every instruction.
 */
class RouteGeometryTest {

    // An L-shaped route: 100 m north from the origin, then 50 m east.
    private val corner = Geo.offset(ORIGIN, east = 0.0, north = 100.0)
    private val end = Geo.offset(ORIGIN, east = 50.0, north = 100.0)
    private val geometry = RouteGeometry(listOf(ORIGIN, corner, end))

    @Test
    fun `total length is the sum of the legs`() {
        assertEquals(150.0, geometry.lengthM, 0.5)
    }

    @Test
    fun `a fix on the first leg snaps to its distance from the start`() {
        val snap = geometry.project(Geo.offset(ORIGIN, east = 0.0, north = 40.0))
        assertEquals(40.0, snap.alongM, 0.5)
        assertEquals(0.0, snap.crossTrackM, 0.5)
    }

    @Test
    fun `a fix beside the route reports how far off it is`() {
        val snap = geometry.project(Geo.offset(ORIGIN, east = 12.0, north = 40.0))
        assertEquals(40.0, snap.alongM, 0.5)
        assertEquals(12.0, snap.crossTrackM, 0.5)
    }

    @Test
    fun `a fix on the second leg counts the first leg too`() {
        val snap = geometry.project(Geo.offset(ORIGIN, east = 30.0, north = 100.0))
        assertEquals(130.0, snap.alongM, 0.5)
        assertEquals(0.0, snap.crossTrackM, 0.5)
    }

    @Test
    fun `the search window keeps a fix near the corner from jumping back down the route`() {
        // A U-shaped route where the return leg runs 10 m beside the outbound one. A fix on
        // the return leg is almost as close to the outbound leg, and without the hint the
        // snap would leap 180 m backwards and re-announce turns already taken.
        val uTurn = RouteGeometry(
            listOf(
                ORIGIN,
                Geo.offset(ORIGIN, east = 0.0, north = 100.0),
                Geo.offset(ORIGIN, east = 10.0, north = 100.0),
                Geo.offset(ORIGIN, east = 10.0, north = 0.0)
            )
        )
        val fix = Geo.offset(ORIGIN, east = 6.0, north = 50.0) // nearer the outbound leg
        val snap = uTurn.project(fix, minAlongM = 100.0)
        assertEquals(160.0, snap.alongM, 0.5)
    }

    @Test
    fun `a point at a given distance along the route is found on the right leg`() {
        val p = geometry.pointAt(125.0)
        val back = geometry.project(p)
        assertEquals(125.0, back.alongM, 0.5)
        assertEquals(0.0, back.crossTrackM, 0.5)
    }

    @Test
    fun `bearing of the route at a distance follows the leg it is on`() {
        assertEquals(0.0, geometry.bearingAt(50.0), 1.0)   // north
        assertEquals(90.0, geometry.bearingAt(120.0), 1.0) // east
    }

    @Test
    fun `splitting at a distance gives the walked part and the part still ahead`() {
        // 125 m in: past the corner, 25 m along the second leg.
        val (walked, ahead) = geometry.split(125.0)
        assertEquals(listOf(ORIGIN, corner), walked.dropLast(1))
        assertEquals(125.0, RouteGeometry(walked).lengthM, 0.5)
        assertEquals(25.0, RouteGeometry(ahead).lengthM, 0.5)
        assertEquals(walked.last(), ahead.first())
        assertEquals(end, ahead.last())
    }

    @Test
    fun `splitting before the start leaves everything ahead`() {
        val (walked, ahead) = geometry.split(0.0)
        assertEquals(1, walked.size)
        assertEquals(150.0, RouteGeometry(ahead).lengthM, 0.5)
    }

    companion object {
        val ORIGIN = Geo.LatLng(28.6000, 77.2000)
    }
}
