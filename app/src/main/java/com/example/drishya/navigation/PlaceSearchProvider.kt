package com.example.drishya.navigation

import android.util.Log
import com.example.drishya.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Turns spoken place names into coordinates, so a user can say "take me to the nearest
 * pharmacy" or "navigate to Connaught Place" instead of being limited to the handful of
 * tokens the indoor map knows.
 *
 * Uses Places API (New) `searchText` with a location bias around the user, which is what
 * makes "the nearest pharmacy" resolve to the one down the road rather than one in
 * another city. Falls back to the Geocoding API for inputs that are addresses rather
 * than businesses.
 *
 * Everything degrades to null on any failure — a place lookup that doesn't resolve must
 * leave the user exactly where they were, not in a broken navigation state.
 */
class PlaceSearchProvider {

    private val TAG = "PlaceSearchProvider"
    private val scope = CoroutineScope(Dispatchers.IO)

    private val mapsKey: String get() = BuildConfig.MAPS_API_KEY

    /** A resolved real-world destination. [name] is what gets spoken back to the user. */
    data class Place(
        val name: String,
        val lat: Double,
        val lng: Double,
        /** Straight-line meters from the search origin, when known. */
        val distanceM: Float? = null
    )

    /** True when outdoor place search is usable at all (a key is configured). */
    val isAvailable: Boolean get() = mapsKey.isNotBlank()

    /**
     * Resolves [query] near ([nearLat], [nearLng]) and delivers the best match, or null.
     * Runs off the main thread; the callback fires on a background thread.
     */
    fun findPlace(
        query: String,
        nearLat: Double,
        nearLng: Double,
        onResult: (Place?) -> Unit
    ) {
        if (!isAvailable) {
            Log.w(TAG, "No Maps key configured — outdoor place search unavailable")
            onResult(null)
            return
        }
        scope.launch {
            val place = try {
                searchText(query, nearLat, nearLng) ?: geocode(query)
            } catch (e: Exception) {
                Log.w(TAG, "Place lookup failed for \"$query\": ${e.message}")
                null
            }
            onResult(place)
        }
    }

    /**
     * Several candidates for the search screen, nearest-first.
     *
     * Voice picks the single best match automatically, but a person looking at a map wants
     * to choose — "hospital" near you is a dozen places, and guessing one of them is how a
     * blind user ends up walking to the wrong door.
     */
    fun searchPlaces(
        query: String,
        nearLat: Double,
        nearLng: Double,
        limit: Int = 8,
        onResult: (List<Place>) -> Unit
    ) {
        if (!isAvailable || query.isBlank()) {
            onResult(emptyList())
            return
        }
        scope.launch {
            val places = try {
                searchTextMulti(query, nearLat, nearLng, limit)
                    .ifEmpty { listOfNotNull(geocode(query)) }
            } catch (e: Exception) {
                Log.w(TAG, "Place search failed for \"$query\": ${e.message}")
                emptyList()
            }
            onResult(places)
        }
    }

    /** Places API (New) text search, biased to a radius around the user. */
    private fun searchText(query: String, nearLat: Double, nearLng: Double): Place? =
        searchTextMulti(query, nearLat, nearLng, 1).firstOrNull()

    private fun searchTextMulti(
        query: String,
        nearLat: Double,
        nearLng: Double,
        limit: Int
    ): List<Place> {
        val connection = URL(PLACES_SEARCH_URL).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("X-Goog-Api-Key", mapsKey)
            // Field mask is mandatory and bounds the per-request cost: display name and
            // location are all that navigation needs.
            connection.setRequestProperty(
                "X-Goog-FieldMask",
                "places.displayName,places.location,places.formattedAddress"
            )

            val body = JSONObject()
                .put("textQuery", query)
                .put("maxResultCount", limit.coerceIn(1, 20))
                .put("languageCode", "en")
                .apply {
                    // Only bias when we actually have a fix; (0,0) would bias to the
                    // Atlantic and quietly return nonsense.
                    if (nearLat != 0.0 || nearLng != 0.0) {
                        put(
                            "locationBias",
                            JSONObject().put(
                                "circle",
                                JSONObject()
                                    .put(
                                        "center",
                                        JSONObject().put("latitude", nearLat).put("longitude", nearLng)
                                    )
                                    .put("radius", SEARCH_BIAS_RADIUS_M)
                            )
                        )
                    }
                }
                .toString()
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            if (connection.responseCode != 200) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }?.take(300)
                Log.w(TAG, "Places HTTP ${connection.responseCode}: $detail")
                return emptyList()
            }

            val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val places = root.optJSONArray("places") ?: return emptyList()
            val results = ArrayList<Place>(places.length())
            for (i in 0 until places.length()) {
                val entry = places.getJSONObject(i)
                val location = entry.optJSONObject("location") ?: continue
                val lat = location.optDouble("latitude")
                val lng = location.optDouble("longitude")
                val name = entry.optJSONObject("displayName")?.optString("text")
                    ?.takeIf { it.isNotBlank() }
                    ?: entry.optString("formattedAddress").takeIf { it.isNotBlank() }
                    ?: query
                val away = if (nearLat != 0.0 || nearLng != 0.0) {
                    val out = FloatArray(1)
                    android.location.Location.distanceBetween(nearLat, nearLng, lat, lng, out)
                    out[0]
                } else null
                results.add(Place(name, lat, lng, away))
            }
            // Nearest first: for someone walking, "which one is closest" is the question.
            return results.sortedBy { it.distanceM ?: Float.MAX_VALUE }
        } finally {
            connection.disconnect()
        }
    }

    /** Geocoding API fallback — better for literal addresses than for business names. */
    private fun geocode(query: String): Place? {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "$GEOCODE_URL?address=$encoded&key=$mapsKey"
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            if (connection.responseCode != 200) return null
            val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            if (root.optString("status") != "OK") {
                Log.w(TAG, "Geocoding status ${root.optString("status")}")
                return null
            }
            val results = root.optJSONArray("results") ?: return null
            if (results.length() == 0) return null
            val first = results.getJSONObject(0)
            val loc = first.optJSONObject("geometry")?.optJSONObject("location") ?: return null
            return Place(
                name = first.optString("formatted_address").takeIf { it.isNotBlank() } ?: query,
                lat = loc.optDouble("lat"),
                lng = loc.optDouble("lng")
            )
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val PLACES_SEARCH_URL = "https://places.googleapis.com/v1/places:searchText"
        private const val GEOCODE_URL = "https://maps.googleapis.com/maps/api/geocode/json"

        /** Bias radius (m) around the user — wide enough for a town, tight enough to
         * keep "pharmacy" from matching one in the next city. */
        private const val SEARCH_BIAS_RADIUS_M = 15000.0
    }
}
