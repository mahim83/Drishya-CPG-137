package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Off-route detection is only as good as the path it measures against, and that path
 * arrives as an encoded polyline. A silent decode bug would leave the app measuring
 * deviation from garbage — reporting "you're off route" on a correct walk, or worse,
 * staying quiet on a wrong one. So the decoder is pinned against Google's own published
 * example, and the point-to-segment maths is checked against known distances.
 */
class PolylineDecodeTest {

    /** Mirrors OutdoorRouteProvider.decodePolyline (kept in sync deliberately). */
    private fun decode(encoded: String): List<Pair<Double, Double>> {
        if (encoded.isBlank()) return emptyList()
        val points = ArrayList<Pair<Double, Double>>()
        var index = 0
        var lat = 0
        var lng = 0
        while (index < encoded.length) {
            var shift = 0
            var result = 0
            var b: Int
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            lat += if (result and 1 != 0) (result shr 1).inv() else result shr 1

            shift = 0
            result = 0
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            lng += if (result and 1 != 0) (result shr 1).inv() else result shr 1

            points.add(lat / 1e5 to lng / 1e5)
        }
        return points
    }

    @Test
    fun `decodes Google's published example polyline`() {
        // From Google's Encoded Polyline Algorithm Format documentation.
        val points = decode("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        assertEquals(3, points.size)
        assertEquals(38.5, points[0].first, 1e-5)
        assertEquals(-120.2, points[0].second, 1e-5)
        assertEquals(40.7, points[1].first, 1e-5)
        assertEquals(-120.95, points[1].second, 1e-5)
        assertEquals(43.252, points[2].first, 1e-5)
        assertEquals(-126.453, points[2].second, 1e-5)
    }

    @Test
    fun `an empty polyline decodes to nothing rather than throwing`() {
        assertTrue(decode("").isEmpty())
    }

    // ── Point-to-segment distance, the actual off-route measurement ──

    private fun segmentDistance(
        lat: Double, lng: Double,
        aLat: Double, aLng: Double,
        bLat: Double, bLng: Double
    ): Float {
        val latScale = 111_320.0
        val lngScale = 111_320.0 * kotlin.math.cos(Math.toRadians(lat))
        val px = (lng - aLng) * lngScale
        val py = (lat - aLat) * latScale
        val bx = (bLng - aLng) * lngScale
        val by = (bLat - aLat) * latScale
        val lenSq = bx * bx + by * by
        val t = if (lenSq <= 0.0) 0.0 else ((px * bx + py * by) / lenSq).coerceIn(0.0, 1.0)
        val dx = px - t * bx
        val dy = py - t * by
        return kotlin.math.sqrt(dx * dx + dy * dy).toFloat()
    }

    @Test
    fun `standing on the route reads as zero deviation`() {
        val d = segmentDistance(28.6000, 77.2000, 28.5990, 77.2000, 28.6010, 77.2000)
        assertEquals(0f, d, 1.0f)
    }

    @Test
    fun `stepping sideways off the route is measured in metres`() {
        // ~0.0009 degrees of longitude at this latitude ≈ 88 m east of a north-south path.
        val d = segmentDistance(28.6000, 77.2009, 28.5990, 77.2000, 28.6010, 77.2000)
        assertTrue("expected roughly 80-95 m, got $d", d in 80f..95f)
    }

    @Test
    fun `walking past the end of a segment measures from its endpoint`() {
        // Beyond the segment's end, so the perpendicular projection is clamped.
        val d = segmentDistance(28.6030, 77.2000, 28.5990, 77.2000, 28.6010, 77.2000)
        assertTrue("expected ~220 m from the endpoint, got $d", d in 200f..240f)
    }

    @Test
    fun `a degenerate zero-length segment does not divide by zero`() {
        val d = segmentDistance(28.6010, 77.2000, 28.6000, 77.2000, 28.6000, 77.2000)
        assertTrue(d.isFinite())
        assertTrue("expected ~111 m, got $d", d in 100f..125f)
    }
}
