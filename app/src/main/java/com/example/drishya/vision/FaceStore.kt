package com.example.drishya.vision

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * On-device gallery of enrolled people. Faceprints (MobileFaceNet embeddings) are stored
 * as JSON in app-private storage and NEVER leave the phone — no cloud upload, by design:
 * these are biometrics of the user's family and friends.
 *
 * Two independent instances exist at runtime (activity pipeline for enrollment, service
 * pipeline for recognition), so every read goes through [loadIfChanged]: the file's
 * lastModified stamp tells the service to pick up freshly enrolled people within seconds,
 * with no cross-process signaling needed.
 *
 * Takes a plain [File] so the whole store is JVM-testable.
 */
class FaceStore(private val file: File) {

    @Volatile
    private var cache: List<EnrolledPerson> = emptyList()

    @Volatile
    private var cacheStamp = -1L

    /** Current gallery, re-reading the file only when it changed on disk. */
    fun loadIfChanged(): List<EnrolledPerson> {
        val stamp = if (file.exists()) file.lastModified() else 0L
        if (stamp != cacheStamp) {
            cache = readFile()
            cacheStamp = stamp
        }
        return cache
    }

    fun addPerson(name: String, embeddings: List<FloatArray>) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Person name must not be blank" }
        require(embeddings.isNotEmpty()) { "At least one enrollment shot is required" }
        // Re-enrolling an existing name replaces them (fresh shots beat stale ones).
        val updated = readFile().filterNot { it.name.equals(trimmed, ignoreCase = true) } +
                EnrolledPerson(trimmed, embeddings)
        writeFile(updated)
    }

    fun removePerson(name: String): Boolean {
        val current = readFile()
        val updated = current.filterNot { it.name.equals(name, ignoreCase = true) }
        if (updated.size == current.size) return false
        writeFile(updated)
        return true
    }

    fun listNames(): List<String> = loadIfChanged().map { it.name }

    private fun readFile(): List<EnrolledPerson> {
        if (!file.exists()) return emptyList()
        return try {
            val root = JSONArray(file.readText())
            (0 until root.length()).map { i ->
                val personJson = root.getJSONObject(i)
                val shotsJson = personJson.getJSONArray("embeddings")
                val shots = (0 until shotsJson.length()).map { s ->
                    val vecJson = shotsJson.getJSONArray(s)
                    FloatArray(vecJson.length()) { d -> vecJson.getDouble(d).toFloat() }
                }
                EnrolledPerson(personJson.getString("name"), shots)
            }
        } catch (e: Exception) {
            // A corrupt gallery must never crash the vision pipeline; start fresh.
            emptyList()
        }
    }

    private fun writeFile(people: List<EnrolledPerson>) {
        val root = JSONArray()
        for (person in people) {
            val shotsJson = JSONArray()
            for (shot in person.embeddings) {
                val vecJson = JSONArray()
                for (v in shot) vecJson.put(v.toDouble())
                shotsJson.put(vecJson)
            }
            root.put(JSONObject().put("name", person.name).put("embeddings", shotsJson))
        }
        // Atomic-ish: write a temp file first so a crash mid-write can't corrupt the gallery.
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
        cacheStamp = -1L // force next loadIfChanged to re-read
    }

    companion object {
        const val FILE_NAME = "enrolled_faces.json"
    }
}
