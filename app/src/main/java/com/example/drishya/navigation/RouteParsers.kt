package com.example.drishya.navigation

import org.json.JSONObject

/** Google's encoded-polyline format (precision 5), shared by Google Routes and OSRM. */
object Polyline {
    /**
     * Each value is a zig-zag encoded delta from the previous one, split into 5-bit chunks
     * with a continuation bit, offset by 63 into printable ASCII. A truncated string yields
     * the points decoded so far rather than failing the whole route.
     */
    fun decode(encoded: String): List<Geo.LatLng> {
        if (encoded.isBlank()) return emptyList()
        val points = ArrayList<Geo.LatLng>()
        var index = 0
        var lat = 0
        var lng = 0
        try {
            while (index < encoded.length) {
                lat += nextValue(encoded, index).also { index = it.second }.first
                lng += nextValue(encoded, index).also { index = it.second }.first
                points.add(Geo.LatLng(lat / 1e5, lng / 1e5))
            }
        } catch (e: IndexOutOfBoundsException) {
            // keep what decoded cleanly
        }
        return points
    }

    private fun nextValue(s: String, start: Int): Pair<Int, Int> {
        var index = start
        var shift = 0
        var result = 0
        var b: Int
        do {
            b = s[index++].code - 63
            result = result or ((b and 0x1f) shl shift)
            shift += 5
        } while (b >= 0x20)
        val value = if (result and 1 != 0) (result shr 1).inv() else result shr 1
        return value to index
    }
}

/**
 * Pulls what a blind walker needs out of Google's instruction text.
 *
 * The text is written for sighted drivers and walkers: compass words, sign names. The
 * phrasing is rebuilt from the maneuver type later; only the street, landmarks and the
 * destination's side survive from here.
 */
internal object InstructionText {
    private val ONTO = Regex("""\bonto (.+?)(?: toward .*)?$""", RegexOption.IGNORE_CASE)
    private val ON = Regex("""\bon (.+?)(?: toward .*)?$""", RegexOption.IGNORE_CASE)
    private val TOWARD = Regex("""\btoward (.+)$""", RegexOption.IGNORE_CASE)
    private val PASS_BY = Regex("""^Pass by (.+?) \(on the (left|right)\)""", RegexOption.IGNORE_CASE)
    private val DESTINATION_SIDE =
        Regex("""Destination will be on the (left|right)""", RegexOption.IGNORE_CASE)

    fun street(text: String): String? {
        val first = text.lineSequence().firstOrNull()?.trim().orEmpty()
        val match = ONTO.find(first) ?: ON.find(first) ?: TOWARD.find(first)
        return match?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun landmark(text: String): Pair<String, Side>? {
        for (line in text.lineSequence().drop(1)) {
            val m = PASS_BY.find(line.trim()) ?: continue
            return m.groupValues[1].trim() to side(m.groupValues[2])
        }
        return null
    }

    fun destinationSide(text: String): Side? =
        DESTINATION_SIDE.find(text)?.groupValues?.get(1)?.let(::side)

    private fun side(word: String): Side =
        if (word.equals("left", ignoreCase = true)) Side.LEFT else Side.RIGHT
}

/** Google Routes API v2 `computeRoutes` response → [WalkingRoute]. */
object GoogleRouteParser {

    /** Null when there is no usable route (no routes, no steps, malformed JSON). */
    fun parse(json: String, destination: Geo.LatLng): WalkingRoute? = try {
        parseOrThrow(json, destination)
    } catch (e: org.json.JSONException) {
        null
    }

    private fun parseOrThrow(json: String, destination: Geo.LatLng): WalkingRoute? {
        val routes = JSONObject(json).optJSONArray("routes") ?: return null
        if (routes.length() == 0) return null
        val route = routes.getJSONObject(0)
        val legs = route.optJSONArray("legs") ?: return null

        val maneuvers = ArrayList<Maneuver>()
        var destinationSide: Side? = null
        for (l in 0 until legs.length()) {
            val steps = legs.getJSONObject(l).optJSONArray("steps") ?: continue
            for (s in 0 until steps.length()) {
                val step = steps.getJSONObject(s)
                val nav = step.optJSONObject("navigationInstruction") ?: continue
                val text = nav.optString("instructions")
                InstructionText.destinationSide(text)?.let { destinationSide = it }

                val latLng = step.optJSONObject("startLocation")?.optJSONObject("latLng") ?: continue
                val lat = latLng.optDouble("latitude")
                val lng = latLng.optDouble("longitude")
                // A step nobody can be guided to is better dropped than carried: a NaN
                // position poisons every distance computed from it.
                if (lat.isNaN() || lng.isNaN()) continue

                val landmark = InstructionText.landmark(text)
                maneuvers.add(
                    Maneuver(
                        type = ManeuverType.fromGoogle(nav.optString("maneuver")),
                        at = Geo.LatLng(lat, lng),
                        street = InstructionText.street(text),
                        landmark = landmark?.first,
                        landmarkSide = landmark?.second
                    )
                )
            }
        }
        if (maneuvers.isEmpty()) return null

        val path = Polyline.decode(route.optJSONObject("polyline")?.optString("encodedPolyline").orEmpty())
        return WalkingRoute(
            path = path,
            maneuvers = maneuvers,
            totalDistanceM = route.optDouble("distanceMeters", 0.0),
            // Routes v2 reports duration as a protobuf string like "930s".
            durationSeconds = route.optString("duration").removeSuffix("s").toIntOrNull() ?: 0,
            destination = destination,
            destinationSide = destinationSide
        )
    }
}

/** OSRM `route/v1` response (with `steps=true&overview=full&geometries=polyline`). */
object OsrmRouteParser {

    fun parse(json: String, destination: Geo.LatLng): WalkingRoute? = try {
        parseOrThrow(json, destination)
    } catch (e: org.json.JSONException) {
        null
    }

    private fun parseOrThrow(json: String, destination: Geo.LatLng): WalkingRoute? {
        val root = JSONObject(json)
        if (root.optString("code") != "Ok") return null
        val routes = root.optJSONArray("routes") ?: return null
        if (routes.length() == 0) return null
        val route = routes.getJSONObject(0)
        val legs = route.optJSONArray("legs") ?: return null

        val maneuvers = ArrayList<Maneuver>()
        var destinationSide: Side? = null
        for (l in 0 until legs.length()) {
            val steps = legs.getJSONObject(l).optJSONArray("steps") ?: continue
            for (s in 0 until steps.length()) {
                val step = steps.getJSONObject(s)
                val maneuver = step.optJSONObject("maneuver") ?: continue
                val location = maneuver.optJSONArray("location") ?: continue
                if (location.length() < 2) continue
                val type = maneuver.optString("type")
                val modifier = maneuver.optString("modifier")
                if (type == "arrive") {
                    destinationSide = when {
                        modifier.contains("left") -> Side.LEFT
                        modifier.contains("right") -> Side.RIGHT
                        else -> null
                    }
                }
                maneuvers.add(
                    Maneuver(
                        type = ManeuverType.fromOsrm(type, modifier),
                        // OSRM orders coordinates [longitude, latitude].
                        at = Geo.LatLng(location.getDouble(1), location.getDouble(0)),
                        street = step.optString("name").takeIf { it.isNotBlank() }
                    )
                )
            }
        }
        if (maneuvers.isEmpty()) return null

        return WalkingRoute(
            path = Polyline.decode(route.optString("geometry")),
            maneuvers = maneuvers,
            totalDistanceM = route.optDouble("distance", 0.0),
            durationSeconds = route.optDouble("duration", 0.0).toInt(),
            destination = destination,
            destinationSide = destinationSide
        )
    }
}
