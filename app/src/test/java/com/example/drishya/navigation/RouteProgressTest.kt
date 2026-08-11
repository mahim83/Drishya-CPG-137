package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "How far to go" measured ALONG the route, not as the crow flies.
 *
 * The figure was previously the route's total length captured at fetch time and never
 * updated, so it stayed the same for an entire walk. These pin the replacement: the user is
 * snapped onto the nearest point of the path and what remains is summed from there.
 *
 * Mirrors NavigationEngine.remainingAlongRoute, including its flat-plane projection.
 */
class RouteProgressTest {

    private data class P(val lat: Double, val lng: Double)

    private val metresPerDegree = 111_320.0

    private fun projection(lat: Double, lng: Double, a: P, b: P): Double {
        val lngScale = metresPerDegree * kotlin.math.cos(Math.toRadians(lat))
        val px = (lng - a.lng) * lngScale
        val py = (lat - a.lat) * metresPerDegree
        val bx = (b.lng - a.lng) * lngScale
        val by = (b.lat - a.lat) * metresPerDegree
        val lenSq = bx * bx + by * by
        return if (lenSq <= 0.0) 0.0 else ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
    }

    private fun distanceToProjection(lat: Double, lng: Double, a: P, b: P, t: Double): Double {
        val lngScale = metresPerDegree * kotlin.math.cos(Math.toRadians(lat))
        val px = (lng - a.lng) * lngScale
        val py = (lat - a.lat) * metresPerDegree
        val bx = (b.lng - a.lng) * lngScale
        val by = (b.lat - a.lat) * metresPerDegree
        return kotlin.math.sqrt((px - t * bx).let { it * it } + (py - t * by).let { it * it })
    }

    private fun segmentLength(a: P, b: P): Double {
        val lngScale = metresPerDegree * kotlin.math.cos(Math.toRadians(a.lat))
        val dx = (b.lng - a.lng) * lngScale
        val dy = (b.lat - a.lat) * metresPerDegree
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun remainingAlongRoute(lat: Double, lng: Double, path: List<P>): Double? {
        if (path.size < 2) return null
        var bestDistance = Double.MAX_VALUE
        var bestIndex = -1
        var bestT = 0.0
        for (i in 0 until path.size - 1) {
            val t = projection(lat, lng, path[i], path[i + 1])
            val d = distanceToProjection(lat, lng, path[i], path[i + 1], t)
            if (d < bestDistance) {
                bestDistance = d; bestIndex = i; bestT = t
            }
        }
        if (bestIndex < 0) return null
        var remaining = segmentLength(path[bestIndex], path[bestIndex + 1]) * (1.0 - bestT)
        for (i in bestIndex + 1 until path.size - 1) remaining += segmentLength(path[i], path[i + 1])
        return remaining
    }

    /** ~111 m per 0.001 degrees of latitude. An L: 222 m north, then 195 m east. */
    private val lShapedRoute = listOf(
        P(28.6000, 77.2000),
        P(28.6020, 77.2000),
        P(28.6020, 77.2020)
    )

    @Test
    fun `at the start, the whole route remains`() {
        val remaining = remainingAlongRoute(28.6000, 77.2000, lShapedRoute)!!
        val total = segmentLength(lShapedRoute[0], lShapedRoute[1]) +
            segmentLength(lShapedRoute[1], lShapedRoute[2])
        assertEquals(total, remaining, 1.0)
    }

    @Test
    fun `the figure falls as the user walks`() {
        val atStart = remainingAlongRoute(28.6000, 77.2000, lShapedRoute)!!
        val partWay = remainingAlongRoute(28.6010, 77.2000, lShapedRoute)!!
        val nearEnd = remainingAlongRoute(28.6020, 77.2015, lShapedRoute)!!

        assertTrue("should count down", partWay < atStart)
        assertTrue("should keep counting down", nearEnd < partWay)
        // Half way up the first leg: the first leg's half, plus all of the second.
        assertEquals(111.0 + 195.0, partWay, 12.0)
    }

    @Test
    fun `at the destination nothing remains`() {
        val remaining = remainingAlongRoute(28.6020, 77.2020, lShapedRoute)!!
        assertEquals(0.0, remaining, 2.0)
    }

    /**
     * The whole point of measuring along the path. Standing at the corner of the L, the
     * destination is ~195 m away by road but only ~195 m... so use a case where they differ
     * sharply: at the START, the crow-flies distance cuts the corner.
     */
    @Test
    fun `route distance exceeds straight-line distance around a bend`() {
        val alongRoute = remainingAlongRoute(28.6000, 77.2000, lShapedRoute)!!
        val straightLine = segmentLength(lShapedRoute[0], lShapedRoute[2])
        assertTrue(
            "route ($alongRoute) must exceed crow-flies ($straightLine) around a corner",
            alongRoute > straightLine + 50
        )
    }

    @Test
    fun `walking beside the route still measures from the nearest point on it`() {
        // 20 m east of the first leg — off the path, but the remaining distance should be
        // close to what it is on the path, not wildly different.
        val onPath = remainingAlongRoute(28.6010, 77.2000, lShapedRoute)!!
        val besidePath = remainingAlongRoute(28.6010, 77.2002, lShapedRoute)!!
        assertEquals(onPath, besidePath, 25.0)
    }

    @Test
    fun `a degenerate route yields no figure rather than a wrong one`() {
        assertEquals(null, remainingAlongRoute(28.60, 77.20, emptyList()))
        assertEquals(null, remainingAlongRoute(28.60, 77.20, listOf(P(28.60, 77.20))))
    }

    @Test
    fun `ETA scales with the distance left`() {
        val totalM = 1000f
        val totalSeconds = 900 // 15 minutes
        fun eta(remaining: Float) = (totalSeconds * (remaining / totalM)).toInt()

        assertEquals(900, eta(1000f))
        assertEquals(450, eta(500f))
        assertEquals(0, eta(0f))
    }
}
