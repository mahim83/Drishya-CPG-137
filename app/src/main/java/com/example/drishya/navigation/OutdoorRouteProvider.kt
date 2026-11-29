package com.example.drishya.navigation

import android.util.Log
import com.example.drishya.BuildConfig
import com.example.drishya.core.GoogleApiHeaders
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fetches real pedestrian turn-by-turn routes.
 *
 * Two providers, tried in order:
 *  1. **Google Routes API** (v2 computeRoutes, WALK mode) when a Maps key is configured.
 *     Its maneuvers are richer and its pedestrian coverage in India is far better than
 *     OSM's, which matters because this is what a blind user actually walks by.
 *  2. **OSRM** (FOSSGIS public instance, foot profile) — no key, no billing. Kept as the
 *     fallback so the app still guides when the key is missing, the quota is exhausted,
 *     or billing is disabled.
 *
 * Results degrade gracefully at every level: if both providers fail the result is null
 * and the caller falls back to straight-line distance guidance, so outdoor navigation
 * never hard-depends on connectivity or on a working API key.
 */
class OutdoorRouteProvider {

    private val TAG = "OutdoorRouteProvider"
    private val scope = CoroutineScope(Dispatchers.IO)

    private val mapsKey: String get() = BuildConfig.MAPS_API_KEY

    /**
     * One spoken maneuver of a walking route. [lat]/[lng] is the point where the maneuver
     * happens; the instruction is announced when the user comes within the trigger radius.
     */
    data class OutdoorStep(
        val instruction: String,
        val lat: Double,
        val lng: Double,
        val distanceM: Float,
        val isArrival: Boolean
    )

    /** A point on the route's path, used for off-route detection. */
    data class RoutePoint(val lat: Double, val lng: Double)

    /**
     * A fetched walking route: the maneuvers to speak, plus the actual path geometry.
     *
     * The path is what makes OFF-ROUTE detection possible. Without it the app can only
     * measure straight-line distance to the destination, which keeps falling as the user
     * walks confidently down the wrong street — the one failure mode a blind pedestrian
     * cannot notice for themselves.
     */
    data class Route(
        val steps: List<OutdoorStep>,
        val path: List<RoutePoint>,
        /** Whole-route figures, already fetched by the field mask but previously discarded
         * — they are what the map's "1.2 km · 15 min" line is made of. */
        val totalDistanceM: Float = 0f,
        val durationSeconds: Int = 0
    )

    /**
     * Requests a walking route and delivers it (or null on any failure) on a background
     * thread. The caller decides what to announce.
     */
    fun fetchWalkingRoute(
        fromLat: Double,
        fromLng: Double,
        toLat: Double,
        toLng: Double,
        onResult: (Route?) -> Unit
    ) {
        scope.launch {
            var route: Route? = null

            if (mapsKey.isNotBlank()) {
                route = try {
                    requestGoogleRoute(fromLat, fromLng, toLat, toLng)
                } catch (e: Exception) {
                    Log.w(TAG, "Google Routes failed: ${e.message}")
                    null
                }
            }

            if (route == null) {
                route = try {
                    requestAndParse(fromLat, fromLng, toLat, toLng)?.let { Route(it, emptyList()) }
                } catch (e: Exception) {
                    Log.w(TAG, "Walking route fetch failed (falling back to straight-line): ${e.message}")
                    null
                }
            }

            onResult(route)
        }
    }

    /**
     * Google Routes API v2 (computeRoutes), WALK travel mode.
     *
     * A field mask is REQUIRED by this API and also keeps the response — and the bill —
     * small: only the navigation instruction and its start location are requested, which
     * is exactly what gets spoken.
     */
    private fun requestGoogleRoute(
        fromLat: Double,
        fromLng: Double,
        toLat: Double,
        toLng: Double
    ): Route? {
        val connection = URL(GOOGLE_ROUTES_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            // Key travels in a header, never in the URL, so it can't leak via request logs.
            connection.setRequestProperty("X-Goog-Api-Key", mapsKey)
            GoogleApiHeaders.apply(connection) // lets the key be restricted to this app
            connection.setRequestProperty(
                "X-Goog-FieldMask",
                "routes.legs.steps.navigationInstruction,routes.legs.steps.startLocation," +
                    "routes.legs.steps.distanceMeters,routes.distanceMeters,routes.duration," +
                    "routes.polyline.encodedPolyline"
            )

            val body = JSONObject()
                .put("origin", latLngNode(fromLat, fromLng))
                .put("destination", latLngNode(toLat, toLng))
                .put("travelMode", "WALK")
                .put("languageCode", "en-US")
                .put("units", "METRIC")
                .toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            if (connection.responseCode != 200) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }?.take(300)
                Log.w(TAG, "Google Routes HTTP ${connection.responseCode}: $detail")
                return null
            }

            val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val routes = root.optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val route0 = routes.getJSONObject(0)
            val legs = route0.optJSONArray("legs") ?: return null
            val encoded = route0.optJSONObject("polyline")?.optString("encodedPolyline").orEmpty()

            val result = mutableListOf<OutdoorStep>()
            for (l in 0 until legs.length()) {
                val steps = legs.getJSONObject(l).optJSONArray("steps") ?: continue
                for (s in 0 until steps.length()) {
                    val step = steps.getJSONObject(s)
                    val nav = step.optJSONObject("navigationInstruction") ?: continue
                    val instruction = nav.optString("instructions").takeIf { it.isNotBlank() } ?: continue
                    val start = step.optJSONObject("startLocation")
                        ?.optJSONObject("latLng") ?: continue
                    val maneuver = nav.optString("maneuver")
                    // optDouble gives NaN for a missing field, and a maneuver at NaN is
                    // one distanceBetween away from throwing — which the caller swallows
                    // by returning, so EVERY later turn on the route goes unannounced.
                    // A step nobody can be guided to is better dropped than carried.
                    val stepLat = start.optDouble("latitude")
                    val stepLng = start.optDouble("longitude")
                    if (stepLat.isNaN() || stepLng.isNaN()) continue
                    result.add(
                        OutdoorStep(
                            instruction = instruction,
                            lat = stepLat,
                            lng = stepLng,
                            distanceM = step.optDouble("distanceMeters", 0.0).toFloat(),
                            // Google marks the final maneuver as a DESTINATION variant;
                            // the caller owns arrival announcements via its own radius check.
                            isArrival = maneuver.startsWith("DESTINATION")
                        )
                    )
                }
            }
            if (result.isEmpty()) return null
            val path = decodePolyline(encoded)
            val totalDistance = route0.optDouble("distanceMeters", 0.0).toFloat()
            // Routes v2 reports duration as a protobuf string like "930s".
            val duration = route0.optString("duration").removeSuffix("s").toIntOrNull() ?: 0
            Log.i(TAG, "Google walking route fetched: ${result.size} maneuvers, ${path.size} path points")
            return Route(result, path, totalDistance, duration)
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Decodes Google's encoded-polyline format into coordinates.
     *
     * Standard algorithm: each value is a zig-zag encoded delta from the previous one,
     * split into 5-bit chunks with a continuation bit, offset by 63 into printable ASCII.
     */
    private fun decodePolyline(encoded: String): List<RoutePoint> {
        if (encoded.isBlank()) return emptyList()
        val points = ArrayList<RoutePoint>()
        var index = 0
        var lat = 0
        var lng = 0
        try {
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

                points.add(RoutePoint(lat / 1e5, lng / 1e5))
            }
        } catch (e: IndexOutOfBoundsException) {
            Log.w(TAG, "Truncated polyline; using ${points.size} decoded points")
        }
        return points
    }

    private fun latLngNode(lat: Double, lng: Double): JSONObject =
        JSONObject().put(
            "location",
            JSONObject().put("latLng", JSONObject().put("latitude", lat).put("longitude", lng))
        )

    private fun requestAndParse(
        fromLat: Double,
        fromLng: Double,
        toLat: Double,
        toLng: Double
    ): List<OutdoorStep>? {
        val url = String.format(
            Locale.US,
            "%s/route/v1/foot/%f,%f;%f,%f?overview=false&steps=true&alternatives=false",
            BASE_URL, fromLng, fromLat, toLng, toLat
        )
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.setRequestProperty("User-Agent", "Drishya-AssistiveNavigation")
        try {
            if (connection.responseCode != 200) {
                Log.w(TAG, "Routing server returned HTTP ${connection.responseCode}")
                return null
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(body)
            if (root.optString("code") != "Ok") return null

            val legs = root.getJSONArray("routes").getJSONObject(0).getJSONArray("legs")
            val result = mutableListOf<OutdoorStep>()
            for (l in 0 until legs.length()) {
                val steps = legs.getJSONObject(l).getJSONArray("steps")
                for (s in 0 until steps.length()) {
                    val step = steps.getJSONObject(s)
                    val maneuver = step.getJSONObject("maneuver")
                    val location = maneuver.getJSONArray("location")
                    val type = maneuver.optString("type")
                    val instruction = buildInstruction(
                        type = type,
                        modifier = maneuver.optString("modifier"),
                        streetName = step.optString("name"),
                        distanceM = step.optDouble("distance", 0.0).toFloat()
                    ) ?: continue
                    result.add(
                        OutdoorStep(
                            instruction = instruction,
                            lat = location.getDouble(1),
                            lng = location.getDouble(0),
                            distanceM = step.optDouble("distance", 0.0).toFloat(),
                            isArrival = type == "arrive"
                        )
                    )
                }
            }
            Log.i(TAG, "Walking route fetched: ${result.size} maneuvers")
            return result.ifEmpty { null }
        } finally {
            connection.disconnect()
        }
    }

    /** Converts an OSRM maneuver into a spoken line; null drops steps not worth a voice. */
    private fun buildInstruction(
        type: String,
        modifier: String,
        streetName: String,
        distanceM: Float
    ): String? {
        val onto = if (streetName.isNotBlank()) " onto $streetName" else ""
        val forMeters = if (distanceM >= 10f) " and continue ${distanceM.toInt()} meters" else ""
        return when (type) {
            "depart" -> "Head ${directionWord(modifier)}$onto$forMeters"
            "arrive" -> "You have arrived at your destination"
            "turn", "end of road", "fork" -> "Turn ${directionWord(modifier)}$onto$forMeters"
            "continue", "new name" ->
                if (modifier.contains("left") || modifier.contains("right"))
                    "Continue ${directionWord(modifier)}$onto$forMeters"
                else null // plain "continue straight" is noise while walking
            "roundabout", "rotary" -> "Enter the roundabout$onto"
            else -> null
        }
    }

    private fun directionWord(modifier: String): String = when (modifier) {
        "sharp left" -> "sharply left"
        "sharp right" -> "sharply right"
        "slight left" -> "slightly left"
        "slight right" -> "slightly right"
        "uturn" -> "around"
        "straight", "" -> "straight ahead"
        else -> modifier // "left" / "right"
    }

    companion object {
        /** Google Routes API v2 — walking directions when a Maps key is configured. */
        private const val GOOGLE_ROUTES_URL =
            "https://routes.googleapis.com/directions/v2:computeRoutes"

        // FOSSGIS-hosted OSRM with the pedestrian ("foot") profile — keyless fallback.
        private const val BASE_URL = "https://routing.openstreetmap.de/routed-foot"
    }
}
