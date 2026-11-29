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
import org.json.JSONObject

/**
 * Fetches real pedestrian routes. Network only — parsing lives in [GoogleRouteParser] /
 * [OsrmRouteParser] (pure, tested) and guidance in [RouteTracker].
 *
 * Two providers, tried in order:
 *  1. **Google Routes API** (v2 computeRoutes, WALK mode) when a Maps key is configured.
 *     Its pedestrian coverage in India is far better than OSM's, which matters because
 *     this is what a blind user actually walks by.
 *  2. **OSRM** (FOSSGIS public instance, foot profile) — no key, no billing. The fallback
 *     when the key is missing, the quota is exhausted, or billing is disabled. It now asks
 *     for the full path geometry too, so off-route and wrong-way detection work on it.
 *
 * If both fail the result is null and the engine falls back to straight-line guidance, so
 * outdoor navigation never hard-depends on connectivity or a working key.
 */
class OutdoorRouteProvider {

    private val TAG = "OutdoorRouteProvider"
    private val scope = CoroutineScope(Dispatchers.IO)

    private val mapsKey: String get() = BuildConfig.MAPS_API_KEY

    /** Requests a walking route; delivers it (or null) on a background thread. */
    fun fetchWalkingRoute(from: Geo.LatLng, to: Geo.LatLng, onResult: (WalkingRoute?) -> Unit) {
        scope.launch {
            var route: WalkingRoute? = null
            if (mapsKey.isNotBlank()) {
                route = try {
                    requestGoogle(from, to)
                } catch (e: Exception) {
                    Log.w(TAG, "Google Routes failed: ${e.message}")
                    null
                }
            }
            if (route == null) {
                route = try {
                    requestOsrm(from, to)
                } catch (e: Exception) {
                    Log.w(TAG, "OSRM failed (falling back to straight-line): ${e.message}")
                    null
                }
            }
            onResult(route)
        }
    }

    private fun requestGoogle(from: Geo.LatLng, to: Geo.LatLng): WalkingRoute? {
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
            // A field mask is REQUIRED by this API and keeps the response — and the bill —
            // down to what guidance uses.
            connection.setRequestProperty(
                "X-Goog-FieldMask",
                "routes.legs.steps.navigationInstruction,routes.legs.steps.startLocation," +
                    "routes.legs.steps.distanceMeters,routes.distanceMeters,routes.duration," +
                    "routes.polyline.encodedPolyline"
            )

            val body = JSONObject()
                .put("origin", latLngNode(from))
                .put("destination", latLngNode(to))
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
            val json = connection.inputStream.bufferedReader().use { it.readText() }
            return GoogleRouteParser.parse(json, to)?.also {
                Log.i(TAG, "Google route: ${it.maneuvers.size} maneuvers, ${it.path.size} path points")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun requestOsrm(from: Geo.LatLng, to: Geo.LatLng): WalkingRoute? {
        val url = String.format(
            Locale.US,
            "%s/route/v1/foot/%f,%f;%f,%f?overview=full&geometries=polyline&steps=true&alternatives=false",
            OSRM_URL, from.lng, from.lat, to.lng, to.lat
        )
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.setRequestProperty("User-Agent", "Drishya-AssistiveNavigation")
        try {
            if (connection.responseCode != 200) {
                Log.w(TAG, "OSRM returned HTTP ${connection.responseCode}")
                return null
            }
            val json = connection.inputStream.bufferedReader().use { it.readText() }
            return OsrmRouteParser.parse(json, to)?.also {
                Log.i(TAG, "OSRM route: ${it.maneuvers.size} maneuvers, ${it.path.size} path points")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun latLngNode(p: Geo.LatLng): JSONObject =
        JSONObject().put(
            "location",
            JSONObject().put("latLng", JSONObject().put("latitude", p.lat).put("longitude", p.lng))
        )

    companion object {
        private const val GOOGLE_ROUTES_URL =
            "https://routes.googleapis.com/directions/v2:computeRoutes"

        /** FOSSGIS-hosted OSRM with the pedestrian ("foot") profile — keyless fallback. */
        private const val OSRM_URL = "https://routing.openstreetmap.de/routed-foot"
    }
}
