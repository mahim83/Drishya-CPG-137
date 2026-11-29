package com.example.drishya.navigation

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sqrt

/** Small, dependency-free geodesy for walking distances. Pure Kotlin: JVM-testable. */
object Geo {

    data class LatLng(val lat: Double, val lng: Double)

    /** Metres per degree of latitude; longitude is scaled by cos(latitude). */
    const val METRES_PER_DEGREE = 111_320.0

    /**
     * The point [east]/[north] metres from [origin], on a local flat plane. Over walking
     * distances (well under a few km) the error is centimetres.
     */
    fun offset(origin: LatLng, east: Double, north: Double): LatLng = LatLng(
        lat = origin.lat + north / METRES_PER_DEGREE,
        lng = origin.lng + east / (METRES_PER_DEGREE * cos(Math.toRadians(origin.lat)))
    )

    /** Flat-plane distance in metres. Accurate to well under 1% at walking scale. */
    fun distanceM(a: LatLng, b: LatLng): Double {
        val (dx, dy) = local(a, b)
        return sqrt(dx * dx + dy * dy)
    }

    /** Compass bearing from [a] to [b], degrees clockwise from north, in [0, 360). */
    fun bearingDeg(a: LatLng, b: LatLng): Double {
        val (dx, dy) = local(a, b)
        val deg = Math.toDegrees(atan2(dx, dy))
        return (deg + 360.0) % 360.0
    }

    /** [b] relative to [a] in metres: (east, north). */
    internal fun local(a: LatLng, b: LatLng): Pair<Double, Double> {
        val lngScale = METRES_PER_DEGREE * cos(Math.toRadians(a.lat))
        return (b.lng - a.lng) * lngScale to (b.lat - a.lat) * METRES_PER_DEGREE
    }
}

/**
 * A walking route's path as a measured line, so any GPS fix can be described as
 * "this far along the route, this far off it".
 *
 * That pair is what all outdoor guidance is built on. Measuring distance to a turn as a
 * straight line from the user — what the app used to do — breaks as soon as GPS skips past
 * the turn's small trigger circle: the turn is never "reached" and every later instruction
 * is lost. Distance *along the route* only ever grows as the user walks, so a turn is
 * passed whether or not a fix ever landed near it.
 */
class RouteGeometry(val points: List<Geo.LatLng>) {

    /** Distance from the start to each point. */
    private val cumulative: DoubleArray = DoubleArray(points.size).also { cum ->
        for (i in 1 until points.size) cum[i] = cum[i - 1] + Geo.distanceM(points[i - 1], points[i])
    }

    val lengthM: Double get() = if (cumulative.isEmpty()) 0.0 else cumulative.last()

    data class Snap(
        /** Metres from the start of the route to the snapped point. */
        val alongM: Double,
        /** Metres between the fix and the route. */
        val crossTrackM: Double,
        /** Index of the segment the fix snapped to (segment i runs points[i] → points[i+1]). */
        val segment: Int
    )

    /**
     * Snaps [p] to the nearest point of the route lying between [minAlongM] and
     * [maxAlongM]. The window is how a tracker keeps a fix from jumping to a part of the
     * route that doubles back nearby — without it, a U-shaped street would teleport the
     * user to the other side and replay turns they already took.
     */
    fun project(
        p: Geo.LatLng,
        minAlongM: Double = Double.NEGATIVE_INFINITY,
        maxAlongM: Double = Double.POSITIVE_INFINITY
    ): Snap {
        if (points.size < 2) {
            val d = if (points.isEmpty()) Double.MAX_VALUE else Geo.distanceM(points[0], p)
            return Snap(0.0, d, 0)
        }
        var best = Snap(0.0, Double.MAX_VALUE, 0)
        for (i in 0 until points.size - 1) {
            val start = cumulative[i]
            val len = cumulative[i + 1] - start
            if (start > maxAlongM || start + len < minAlongM) continue

            // Range of t on this segment that lies inside the window.
            val tMin = if (len <= 0.0) 0.0 else ((minAlongM - start) / len).coerceIn(0.0, 1.0)
            val tMax = if (len <= 0.0) 0.0 else ((maxAlongM - start) / len).coerceIn(0.0, 1.0)

            val (bx, by) = Geo.local(points[i], points[i + 1])
            val (px, py) = Geo.local(points[i], p)
            val lenSq = bx * bx + by * by
            val t = (if (lenSq <= 0.0) 0.0 else (px * bx + py * by) / lenSq).coerceIn(tMin, tMax)
            val dx = px - t * bx
            val dy = py - t * by
            val d = sqrt(dx * dx + dy * dy)
            if (d < best.crossTrackM) best = Snap(start + t * len, d, i)
        }
        return best
    }

    /** The point on the route [alongM] metres from the start (clamped to the route). */
    fun pointAt(alongM: Double): Geo.LatLng {
        if (points.isEmpty()) return Geo.LatLng(0.0, 0.0)
        if (points.size == 1 || alongM <= 0.0) return points.first()
        if (alongM >= lengthM) return points.last()
        val i = segmentAt(alongM)
        val len = cumulative[i + 1] - cumulative[i]
        val t = if (len <= 0.0) 0.0 else (alongM - cumulative[i]) / len
        val (bx, by) = Geo.local(points[i], points[i + 1])
        return Geo.offset(points[i], east = bx * t, north = by * t)
    }

    /**
     * The route cut at [alongM]: the part already walked and the part still ahead. Both
     * share the cut point, so drawn together they meet with no gap. This is what lets the
     * map grey out the route behind the walker, as Google Maps does.
     */
    fun split(alongM: Double): Pair<List<Geo.LatLng>, List<Geo.LatLng>> {
        if (points.size < 2) return points to points
        val at = alongM.coerceIn(0.0, lengthM)
        val cut = pointAt(at)
        val walked = ArrayList<Geo.LatLng>()
        val ahead = ArrayList<Geo.LatLng>()
        for (i in points.indices) {
            if (cumulative[i] < at) walked.add(points[i])
        }
        walked.add(cut)
        ahead.add(cut)
        for (i in points.indices) {
            if (cumulative[i] > at) ahead.add(points[i])
        }
        return walked to ahead
    }

    /** Direction of travel along the route at [alongM], degrees from north. */
    fun bearingAt(alongM: Double): Double {
        if (points.size < 2) return 0.0
        var i = segmentAt(alongM.coerceIn(0.0, lengthM))
        // Skip zero-length segments (duplicate points), which have no direction.
        while (i < points.size - 2 && cumulative[i + 1] - cumulative[i] <= 0.01) i++
        return Geo.bearingDeg(points[i], points[i + 1])
    }

    private fun segmentAt(alongM: Double): Int {
        for (i in 0 until points.size - 1) {
            if (alongM <= cumulative[i + 1]) return i
        }
        return points.size - 2
    }
}
