package com.example.drishya.navigation

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Which way the user is facing, in TRUE-north degrees, outdoors.
 *
 * Indoors the app deliberately uses a magnetometer-free relative heading, because building
 * steel swings a compass wildly. Outdoors that choice inverts: a route's turns are expressed
 * against real-world bearings, so "turn left" is meaningless without an absolute reference.
 *
 * Neither available source is sufficient alone:
 *
 *  - The COMPASS (rotation vector + declination) works while standing still, which is
 *    exactly when a user asks "which way do I go?" — but it is dragged around by parked
 *    cars, railings, gates and magnetic phone cases.
 *  - GPS BEARING (course over ground) is immune to all magnetic interference, but it only
 *    exists while genuinely moving; standing at a junction it is stale or absent.
 *
 * So this fuses them: GPS wins at walking speed, the compass takes over when stationary,
 * and between the two thresholds they cross-fade rather than snapping — a heading that
 * jumps 40 degrees as you slow down reads as the app being confused.
 *
 * Pure Kotlin with an injectable clock so the whole fusion rule is unit-testable.
 */
class OutdoorHeading(private val clock: () -> Long = { System.currentTimeMillis() }) {

    /** Where the current answer came from — surfaced in the UI so a bad fix is explainable. */
    enum class Source { NONE, COMPASS, GPS, FUSED }

    data class Fix(val degrees: Float, val source: Source, val trustworthy: Boolean)

    private var compassDeg: Float? = null
    private var compassAtMs = 0L

    private var gpsDeg: Float? = null
    private var gpsAtMs = 0L
    private var gpsSpeedMps = 0f

    /**
     * Magnetic sensor reading, already converted to TRUE north by the caller (add
     * GeomagneticField.declination to the magnetic azimuth — an uncorrected compass is
     * off by degrees that matter over a long street).
     */
    fun noteCompass(trueNorthDegrees: Float) {
        compassDeg = normalize(trueNorthDegrees)
        compassAtMs = clock()
    }

    /** A GPS fix's course over ground. [speedMps] decides whether it can be believed. */
    fun noteGpsBearing(bearingDegrees: Float, speedMps: Float) {
        gpsSpeedMps = speedMps
        if (speedMps >= MIN_GPS_SPEED_MPS) {
            gpsDeg = normalize(bearingDegrees)
            gpsAtMs = clock()
        }
    }

    /** Forgets everything — used when a session ends or the mode flips back indoors. */
    fun reset() {
        compassDeg = null
        gpsDeg = null
        compassAtMs = 0L
        gpsAtMs = 0L
        gpsSpeedMps = 0f
    }

    /**
     * The best current heading, or null when nothing usable is known.
     *
     * [Fix.trustworthy] is false when only a stale or lone weak source is left; callers
     * should soften wording ("the turn is on your left" → "look for the turn") rather than
     * assert a direction they cannot back up.
     */
    fun current(): Fix? {
        val now = clock()
        val compass = compassDeg?.takeIf { now - compassAtMs <= COMPASS_STALE_MS }
        val gps = gpsDeg?.takeIf { now - gpsAtMs <= GPS_STALE_MS }

        // Moving properly: course over ground beats any compass reading.
        if (gps != null && gpsSpeedMps >= FULL_GPS_SPEED_MPS) {
            return Fix(gps, Source.GPS, trustworthy = true)
        }

        // Both present in the transition band — blend by how fast they're going, so the
        // answer drifts between sources instead of jumping.
        if (gps != null && compass != null) {
            val weight = ((gpsSpeedMps - MIN_GPS_SPEED_MPS) /
                (FULL_GPS_SPEED_MPS - MIN_GPS_SPEED_MPS)).coerceIn(0f, 1f)
            return Fix(blend(compass, gps, weight), Source.FUSED, trustworthy = true)
        }

        if (compass != null) {
            // Standing still with only a compass: usable, but this is the reading that
            // parked cars and railings corrupt, so it is not asserted as reliable.
            return Fix(compass, Source.COMPASS, trustworthy = gpsSpeedMps < MIN_GPS_SPEED_MPS)
        }

        if (gps != null) return Fix(gps, Source.GPS, trustworthy = false)

        return null
    }

    /**
     * Turn direction from the user's facing to a target bearing, as a spoken word.
     * Returns null when the heading isn't known well enough to claim a side.
     */
    fun turnTowards(targetBearingDeg: Float): String? {
        val fix = current() ?: return null
        if (!fix.trustworthy) return null
        return describeTurn(relativeAngle(fix.degrees, targetBearingDeg))
    }

    companion object {
        /** Below this the GPS course is noise, not a direction. */
        const val MIN_GPS_SPEED_MPS = 0.6f

        /** At or above a normal walking pace, trust GPS course completely. */
        const val FULL_GPS_SPEED_MPS = 1.2f

        private const val COMPASS_STALE_MS = 3_000L
        private const val GPS_STALE_MS = 10_000L

        /** 0-360. */
        fun normalize(deg: Float): Float {
            var d = deg % 360f
            if (d < 0f) d += 360f
            return d
        }

        /**
         * Signed smallest angle from [from] to [to]: negative = left, positive = right.
         * Range (-180, 180].
         */
        fun relativeAngle(from: Float, to: Float): Float {
            var diff = normalize(to) - normalize(from)
            if (diff > 180f) diff -= 360f
            if (diff <= -180f) diff += 360f
            return diff
        }

        /**
         * Circular mean of two bearings. Averaging the numbers directly is wrong across
         * the 0/360 wrap — 350 and 10 must blend to 0, not 180 — so this goes through
         * unit vectors.
         */
        fun blend(a: Float, b: Float, weightB: Float): Float {
            val wa = 1f - weightB
            val ar = Math.toRadians(a.toDouble())
            val br = Math.toRadians(b.toDouble())
            val x = wa * cos(ar) + weightB * cos(br)
            val y = wa * sin(ar) + weightB * sin(br)
            return normalize(Math.toDegrees(kotlin.math.atan2(y, x)).toFloat())
        }

        /** Bearing from one coordinate to another, in true-north degrees. */
        fun bearingBetween(fromLat: Double, fromLng: Double, toLat: Double, toLng: Double): Float {
            val lat1 = Math.toRadians(fromLat)
            val lat2 = Math.toRadians(toLat)
            val dLng = Math.toRadians(toLng - fromLng)
            val y = sin(dLng) * cos(lat2)
            val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLng)
            return normalize(Math.toDegrees(kotlin.math.atan2(y, x)).toFloat())
        }

        /**
         * Plain words for a relative angle. Deliberately coarse: a blind pedestrian can act
         * on "slightly left", not on "bear 23 degrees".
         */
        fun describeTurn(relativeDeg: Float): String = when {
            abs(relativeDeg) <= 20f -> "straight ahead"
            abs(relativeDeg) >= 150f -> "behind you"
            relativeDeg < -110f -> "sharp left"
            relativeDeg > 110f -> "sharp right"
            relativeDeg < -50f -> "on your left"
            relativeDeg > 50f -> "on your right"
            relativeDeg < 0f -> "slightly left"
            else -> "slightly right"
        }

        /** Compass point for orientation statements ("you're facing north"). */
        fun compassPoint(deg: Float): String {
            val d = normalize(deg)
            val points = listOf(
                "north", "north-east", "east", "south-east",
                "south", "south-west", "west", "north-west"
            )
            return points[(((d + 22.5f) % 360f) / 45f).toInt()]
        }
    }
}
