package com.example.drishya.mapping

import android.content.Context
import android.util.Log
import com.example.drishya.navigation.IndoorMap
import java.io.File
import org.json.JSONObject

/**
 * Owns the user-installed indoor map file in app-internal storage. IndoorMap loads
 * this file (when present and valid) in preference to the bundled asset.
 *
 * Installs are ATOMIC with a backup: validate → write temp → back up current → rename.
 * A crash or bad payload at any point leaves either the previous map or the bundled
 * asset in charge — navigation can never end up with a half-written map.
 */
object MapStore {

    private const val TAG = "MapStore"
    const val MAP_FILE_NAME = "indoor_map.json"

    fun userMapFile(context: Context): File = File(context.filesDir, MAP_FILE_NAME)

    fun hasUserMap(context: Context): Boolean = userMapFile(context).exists()

    /**
     * Installs [mapJson] (already translated to Drishya schema) as the active map.
     * Returns true on success. Throws [IllegalArgumentException] if the payload fails
     * validation — in which case nothing on disk has changed.
     */
    fun install(context: Context, mapJson: String): Boolean {
        // Hard gate: identical validation to what navigation runs at startup.
        IndoorMap(mapJson)

        val target = userMapFile(context)
        val tmp = File(context.filesDir, "$MAP_FILE_NAME.tmp")
        val backup = File(context.filesDir, "$MAP_FILE_NAME.bak")
        return try {
            tmp.writeText(mapJson)
            if (target.exists()) {
                backup.delete()
                target.copyTo(backup, overwrite = true)
            }
            // No pre-delete. rename(2) replaces an existing file atomically, so removing
            // the target first bought nothing and opened a window — however short — in
            // which the user had no map at all. The whole point of this sequence is that
            // there is never such a window.
            val renamed = tmp.renameTo(target)
            if (!renamed) {
                // Rare filesystem refusal — fall back to a direct write of validated content.
                target.writeText(mapJson)
                tmp.delete()
            }
            Log.i(TAG, "User map installed (${mapJson.length} bytes)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Map install failed: ${e.message}")
            tmp.delete()
            // The backup existed only to be written. Nothing ever read it, so a failure
            // partway through this sequence left the user with no map — and a map is a
            // walk through a building, not a file they can fetch again.
            if (!target.exists() && backup.exists()) {
                try {
                    backup.copyTo(target, overwrite = true)
                    Log.i(TAG, "Restored the previous map from backup after a failed install")
                } catch (restore: Exception) {
                    Log.e(TAG, "Backup restore also failed: ${restore.message}")
                }
            }
            false
        }
    }

    /** Removes the user map so navigation returns to the bundled asset map. */
    fun revertToBundled(context: Context): Boolean {
        val removed = userMapFile(context).delete()
        setActiveMapId(context, BUNDLED_MAP_ID)
        if (removed) Log.i(TAG, "User map removed — bundled asset map active again")
        return removed
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Map library: every ingested floor plan is kept as its own file so the user
    // can hold several places (home, hostel, department) and switch between them.
    // ─────────────────────────────────────────────────────────────────────────

    const val BUNDLED_MAP_ID = "bundled"

    data class SavedMap(
        /** Stable id = the file name inside the library directory. */
        val id: String,
        val name: String,
        val createdAtMs: Long,
        /** Number of speakable destinations (non-hidden nodes). */
        val locationCount: Int
    )

    /** A map's drawable geometry: named places and the walkable links between them. */
    data class MapGeometry(
        val places: List<Place>,
        val links: List<Pair<Int, Int>>
    ) {
        data class Place(val name: String, val x: Float, val y: Float)
    }

    /**
     * Reads a saved map's coordinates so it can be DRAWN rather than just listed.
     *
     * A map is a graph of rooms and distances; a list of names tells the user nothing about
     * whether it matches their building. Seeing the shape is how a wrong or drifted
     * recording gets noticed before someone navigates by it.
     */
    fun readGeometry(context: Context, id: String): MapGeometry? {
        val json = try {
            if (id == BUNDLED_MAP_ID) {
                context.assets.open(MAP_FILE_NAME).bufferedReader().use { it.readText() }
            } else {
                File(libraryDir(context), id).takeIf { it.exists() }?.readText() ?: return null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read map $id: ${e.message}")
            return null
        }

        return try {
            val root = JSONObject(json)
            val nodesArray = root.getJSONArray("nodes")
            val places = ArrayList<MapGeometry.Place>()
            val indexById = HashMap<String, Int>()
            for (i in 0 until nodesArray.length()) {
                val n = nodesArray.getJSONObject(i)
                indexById[n.getString("id")] = places.size
                places.add(
                    MapGeometry.Place(
                        name = n.optString("displayName").ifBlank { n.getString("id") },
                        x = n.getDouble("x").toFloat(),
                        y = n.getDouble("y").toFloat()
                    )
                )
            }
            val edgesArray = root.optJSONArray("edges")
            val links = ArrayList<Pair<Int, Int>>()
            if (edgesArray != null) {
                for (i in 0 until edgesArray.length()) {
                    val pair = edgesArray.getJSONArray(i)
                    val a = indexById[pair.getString(0)]
                    val b = indexById[pair.getString(1)]
                    if (a != null && b != null) links.add(a to b)
                }
            }
            MapGeometry(places, links)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed map $id: ${e.message}")
            null
        }
    }

    private fun libraryDir(context: Context): File =
        File(context.filesDir, "maps").apply { mkdirs() }

    /**
     * Stores [mapJson] as a named library entry. The metadata rides INSIDE the map
     * file under a "meta" key — the IndoorMap parser only reads known keys, so a
     * library file is directly installable with no unwrapping.
     */
    fun saveToLibrary(
        context: Context,
        mapJson: String,
        name: String,
        sourceImage: ByteArray? = null
    ): SavedMap {
        val createdAt = System.currentTimeMillis()
        val id = "map_$createdAt.json"
        val withMeta = JSONObject(mapJson).put(
            "meta",
            JSONObject().put("name", name).put("createdAt", createdAt)
        )
        File(libraryDir(context), id).writeText(withMeta.toString(2))

        // Keep the floor plan the map was built FROM. An AI-read plan is a claim about a
        // building, and the only way to check that claim is to see the original next to
        // what the app understood — a graph on its own always looks plausible.
        if (sourceImage != null) {
            try {
                sourceImageFile(context, id).writeBytes(sourceImage)
            } catch (e: Exception) {
                Log.w(TAG, "Could not store source image for $id: ${e.message}")
            }
        }

        Log.i(TAG, "Map saved to library: $id (\"$name\")")
        return SavedMap(id, name, createdAt, countLocations(withMeta))
    }

    /** Where a map's source floor-plan photo lives, if it had one. */
    private fun sourceImageFile(context: Context, id: String): File =
        File(libraryDir(context), id.removeSuffix(".json") + ".jpg")

    fun hasSourceImage(context: Context, id: String): Boolean =
        sourceImageFile(context, id).exists()

    /** Decodes the stored floor plan, downsampled — this is a preview, not the original. */
    fun readSourceImage(context: Context, id: String): android.graphics.Bitmap? {
        val file = sourceImageFile(context, id)
        if (!file.exists()) return null
        return try {
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (e: Exception) {
            Log.w(TAG, "Could not read source image for $id: ${e.message}")
            null
        }
    }

    /** All saved maps, newest first. Unreadable files are skipped, never fatal. */
    fun listLibrary(context: Context): List<SavedMap> {
        val files = libraryDir(context)
            .listFiles { f -> f.name.startsWith("map_") && f.name.endsWith(".json") }
            ?: return emptyList()
        return files.mapNotNull { file ->
            try {
                val root = JSONObject(file.readText())
                val meta = root.optJSONObject("meta")
                SavedMap(
                    id = file.name,
                    name = meta?.optString("name")?.ifBlank { null } ?: file.name,
                    createdAtMs = meta?.optLong("createdAt") ?: file.lastModified(),
                    locationCount = countLocations(root)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Skipping unreadable library map ${file.name}: ${e.message}")
                null
            }
        }.sortedByDescending { it.createdAtMs }
    }

    /**
     * Makes a library map the ACTIVE navigation map (validated copy into the live
     * slot — the library entry itself is never consumed). Returns false untouched
     * on any failure.
     */
    fun activateFromLibrary(context: Context, id: String): Boolean {
        val file = File(libraryDir(context), id)
        if (!file.exists()) return false
        return try {
            if (install(context, file.readText())) {
                setActiveMapId(context, id)
                true
            } else false
        } catch (e: Exception) {
            Log.e(TAG, "Could not activate library map $id: ${e.message}")
            false
        }
    }

    /** Deletes a library entry. The caller handles the was-it-active consequences. */
    fun deleteFromLibrary(context: Context, id: String): Boolean {
        // The plan photo is part of the map; deleting one must not orphan the other.
        sourceImageFile(context, id).takeIf { it.exists() }?.delete()
        val deleted = File(libraryDir(context), id).delete()
        if (deleted) Log.i(TAG, "Library map deleted: $id")
        return deleted
    }

    /** Which map is live: [BUNDLED_MAP_ID] or a library entry's id. */
    fun activeMapId(context: Context): String =
        prefs(context).getString(PREF_ACTIVE_MAP_ID, BUNDLED_MAP_ID) ?: BUNDLED_MAP_ID

    private fun setActiveMapId(context: Context, id: String) {
        prefs(context).edit().putString(PREF_ACTIVE_MAP_ID, id).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("drishya_prefs", Context.MODE_PRIVATE)

    private fun countLocations(root: JSONObject): Int {
        val nodes = root.optJSONArray("nodes") ?: return 0
        var count = 0
        for (i in 0 until nodes.length()) {
            val n = nodes.optJSONObject(i) ?: continue
            if (!n.optBoolean("hidden", false)) count++
        }
        return count
    }

    private const val PREF_ACTIVE_MAP_ID = "active_map_id"
}
