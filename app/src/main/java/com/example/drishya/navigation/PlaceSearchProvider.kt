package com.example.drishya.navigation

import android.util.Log
import com.example.drishya.BuildConfig
import com.example.drishya.core.GoogleApiHeaders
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
            GoogleApiHeaders.apply(connection) // lets the key be restricted to this app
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
                // optDouble yields NaN for a missing field, and distanceBetween THROWS on
                // NaN — so one malformed entry aborted the whole parse and the user was
                // told the place doesn't exist when seven good results had already been
                // read. A coordinate that isn't a number is also not somewhere anyone can
                // be walked to, so the entry is skipped rather than carried forward.
                if (lat.isNaN() || lng.isNaN()) continue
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

    /**
     * Where the user is, in words. Delivers a speech-ready short address, or null.
     *
     * This is the missing half of "where am I". The app already had a fix accurate to a few
     * metres and could only answer with how far away the destination was — so someone who
     * was lost, which is exactly when the question gets asked, learned nothing at all.
     */
    fun describeLocation(lat: Double, lng: Double, onResult: (String?) -> Unit) {
        if (!isAvailable || (lat == 0.0 && lng == 0.0)) {
            onResult(null)
            return
        }
        scope.launch {
            val described = try {
                reverseGeocode(lat, lng)
            } catch (e: Exception) {
                Log.w(TAG, "Reverse geocode failed: ${e.message}")
                null
            }
            onResult(described)
        }
    }

    /**
     * Picks the most descriptive nearby address and shortens it for speech.
     *
     * Result order matters: Google frequently returns a PLUS CODE first — a grid reference
     * like "9928+P4" that is meaningless spoken aloud — so street addresses and premises are
     * preferred explicitly rather than taking result zero.
     */
    private fun reverseGeocode(lat: Double, lng: Double): String? {
        val url = "$GEOCODE_URL?latlng=$lat,$lng&key=$mapsKey"
        val connection = URL(url).openConnection() as HttpURLConnection
        GoogleApiHeaders.apply(connection)
        try {
            connection.connectTimeout = 8000
            connection.readTimeout = 10000
            if (connection.responseCode != 200) return null
            val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            if (root.optString("status") != "OK") {
                Log.w(TAG, "Reverse geocoding status ${root.optString("status")}")
                return null
            }
            val results = root.optJSONArray("results") ?: return null

            var best: String? = null
            var bestRank = Int.MAX_VALUE
            for (i in 0 until results.length()) {
                val entry = results.optJSONObject(i) ?: continue
                val address = entry.optString("formatted_address").takeIf { it.isNotBlank() }
                    ?: continue
                val types = entry.optJSONArray("types")
                val typeList = buildList {
                    if (types != null) for (t in 0 until types.length()) add(types.optString(t))
                }
                val rank = when {
                    "plus_code" in typeList -> 90            // a grid reference; last resort
                    "premise" in typeList -> 0               // a named building: ideal
                    "street_address" in typeList -> 1
                    "route" in typeList -> 2
                    "neighborhood" in typeList -> 3
                    "sublocality" in typeList -> 4
                    "locality" in typeList -> 5
                    else -> 50
                }
                if (rank < bestRank) {
                    bestRank = rank
                    best = address
                }
            }
            return SpokenAddress.forSpeech(best)
        } finally {
            connection.disconnect()
        }
    }

    /** Geocoding API fallback — better for literal addresses than for business names. */
    private fun geocode(query: String): Place? {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "$GEOCODE_URL?address=$encoded&key=$mapsKey"
        val connection = URL(url).openConnection() as HttpURLConnection
        GoogleApiHeaders.apply(connection)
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
            val lat = loc.optDouble("lat")
            val lng = loc.optDouble("lng")
            // A NaN destination is worse than no destination: setNavigationGoal accepts it,
            // the user is told "going to X", and then every guidance tick dies inside a
            // caught distanceBetween — so they walk off with an app that has silently
            // stopped navigating and no way to tell.
            if (lat.isNaN() || lng.isNaN()) {
                Log.w(TAG, "Geocoding returned no usable coordinates for \"$query\"")
                return null
            }
            return Place(
                name = first.optString("formatted_address").takeIf { it.isNotBlank() } ?: query,
                lat = lat,
                lng = lng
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
