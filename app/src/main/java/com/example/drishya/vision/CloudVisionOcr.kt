package com.example.drishya.vision

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.drishya.BuildConfig
import com.example.drishya.core.GoogleApiHeaders
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * Google Cloud Vision OCR, used for the text the user deliberately asks to have read.
 *
 * Why this exists alongside the on-device ML Kit reader rather than replacing it:
 *
 *  - ML Kit's Latin recognizer reads clean, front-on English. Cloud Vision reads angled,
 *    low-contrast, stylised and — critically here — DEVANAGARI text. Indian signage is
 *    routinely bilingual, and the on-device model returns nothing at all for Hindi.
 *  - But a network round trip costs a few hundred milliseconds and needs coverage. The
 *    always-on lane runs continuously and feeds landmark recalibration, where a late fix
 *    is worse than a rough one, and where a stairwell with no signal must still work.
 *
 * So: the continuous lane stays on-device, and this handles "read this", where the user is
 * standing still waiting for an answer and accuracy is the only thing that matters. If the
 * call fails for any reason the caller falls back to the on-device result, so the feature
 * degrades to exactly its previous behaviour rather than breaking.
 */
class CloudVisionOcr {

    private val TAG = "CloudVisionOcr"

    /**
     * `vision.api.key` from local.properties when set, otherwise the same Google key the
     * Routes/Places clients use (restrictable — see GoogleApiHeaders).
     */
    private val apiKey: String get() = BuildConfig.VISION_API_KEY

    val isAvailable: Boolean get() = apiKey.isNotBlank()

    /**
     * What one read produced.
     *
     * [lines] are in reading order — reconstructed from the bounding boxes by [OcrLayout],
     * not the order the API happened to return them. [confidence] is the mean block
     * confidence Vision reported, so the caller can say "I can read part of it" instead of
     * presenting a shaky guess as though it were certain.
     */
    data class Result(
        val lines: List<String>,
        val confidence: Float?,
        val locale: String?,
        val wordCount: Int
    ) {
        val block: String get() = lines.joinToString("\n")
        val isEmpty: Boolean get() = lines.isEmpty()
    }

    /**
     * Reads all text in [bitmap]. Blocking — call from a background thread.
     * Returns null when the request fails, so the caller can fall back.
     */
    fun read(bitmap: Bitmap): Result? {
        if (!isAvailable) return null

        val jpeg = ByteArrayOutputStream().use { out ->
            // Downscale before encoding: Vision gains nothing from a 12 MP frame, and the
            // upload is the slowest part of the round trip on mobile data.
            val scaled = scaleForUpload(bitmap)
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (scaled !== bitmap) scaled.recycle()
            out.toByteArray()
        }

        val body = JSONObject().put(
            "requests",
            JSONArray().put(
                JSONObject()
                    .put("image", JSONObject().put("content", Base64.encodeToString(jpeg, Base64.NO_WRAP)))
                    .put(
                        "features",
                        // DOCUMENT_TEXT_DETECTION handles dense signage and multi-line
                        // notices better than plain TEXT_DETECTION, which is tuned for
                        // sparse text in photos.
                        JSONArray().put(JSONObject().put("type", "DOCUMENT_TEXT_DETECTION"))
                    )
                    .put(
                        "imageContext",
                        JSONObject().put(
                            "languageHints",
                            JSONArray().put("en").put("hi")
                        )
                    )
            )
        ).toString()

        // Key in a header rather than ?key= so it never lands in proxy/request logs.
        val connection = URL(VISION_URL).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("X-Goog-Api-Key", apiKey)
            GoogleApiHeaders.apply(connection) // lets the key be restricted to this app
            connection.outputStream.use { it.write(body.toByteArray()) }

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                val error = connection.errorStream?.bufferedReader()?.readText().orEmpty()
                Log.w(TAG, "Vision HTTP ${connection.responseCode}: ${error.take(300)}")
                return null
            }

            parseText(connection.inputStream.bufferedReader().readText())
        } catch (e: Exception) {
            Log.w(TAG, "Vision request failed: ${e.message}")
            null
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Turns the response into ordered lines.
     *
     * The interesting part is what is NOT done here: the old version took
     * `fullTextAnnotation.text` — a flat string — and replaced newlines with commas,
     * discarding every coordinate the API had returned. That works for one centred sign and
     * silently scrambles anything laid out in columns, because the flat text interleaves
     * them line by line. The per-word boxes are now kept and handed to [OcrLayout], which
     * decides reading order from geometry.
     *
     * `textAnnotations[0]` is the whole page; entries after it are individual words with
     * boxes, which is exactly the shape the layout pass wants.
     */
    private fun parseText(json: String): Result? {
        val response = JSONObject(json).optJSONArray("responses")?.optJSONObject(0) ?: return null
        response.optJSONObject("error")?.let {
            Log.w(TAG, "Vision API error: ${it.optString("message")}")
            return null
        }

        val annotations = response.optJSONArray("textAnnotations")
        val words = ArrayList<OcrLayout.Word>()
        if (annotations != null) {
            for (i in 1 until annotations.length()) { // 0 is the whole page, not a word
                val item = annotations.optJSONObject(i) ?: continue
                val text = item.optString("description").trim()
                if (text.isEmpty()) continue
                boundsOf(item.optJSONObject("boundingPoly"))?.let { (l, t, r, b) ->
                    words.add(OcrLayout.Word(text, l, t, r, b))
                }
            }
        }

        val locale = annotations?.optJSONObject(0)?.optString("locale")?.takeIf { it.isNotBlank() }
        val confidence = meanBlockConfidence(response.optJSONObject("fullTextAnnotation"))

        val lines = if (words.isNotEmpty()) {
            OcrLayout.readingOrder(words)
        } else {
            // No per-word boxes (rare, but the API is entitled to omit them). Fall back to
            // the flat text with its own line breaks preserved — degraded ordering is far
            // better than reporting no text at all.
            response.optJSONObject("fullTextAnnotation")
                ?.optString("text")
                .orEmpty()
                .split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }

        if (lines.isEmpty()) return null
        return Result(lines = lines, confidence = confidence, locale = locale, wordCount = words.size)
    }

    /** Axis-aligned bounds of a boundingPoly's vertices. Absent coordinates mean zero. */
    private fun boundsOf(poly: JSONObject?): Quad? {
        val vertices = poly?.optJSONArray("vertices") ?: return null
        if (vertices.length() == 0) return null
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE
        for (i in 0 until vertices.length()) {
            val v = vertices.optJSONObject(i) ?: continue
            val x = v.optInt("x", 0)
            val y = v.optInt("y", 0)
            if (x < left) left = x
            if (y < top) top = y
            if (x > right) right = x
            if (y > bottom) bottom = y
        }
        if (left > right || top > bottom) return null
        return Quad(left, top, right, bottom)
    }

    private data class Quad(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** Mean of the per-block confidences, or null when Vision reported none. */
    private fun meanBlockConfidence(fullText: JSONObject?): Float? {
        val pages = fullText?.optJSONArray("pages") ?: return null
        var sum = 0.0
        var count = 0
        for (p in 0 until pages.length()) {
            val blocks = pages.optJSONObject(p)?.optJSONArray("blocks") ?: continue
            for (b in 0 until blocks.length()) {
                val block = blocks.optJSONObject(b) ?: continue
                if (!block.has("confidence")) continue
                sum += block.optDouble("confidence", 0.0)
                count++
            }
        }
        return if (count == 0) null else (sum / count).toFloat()
    }

    private fun scaleForUpload(bitmap: Bitmap): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= MAX_UPLOAD_PX) return bitmap
        val ratio = MAX_UPLOAD_PX.toFloat() / longest
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    companion object {
        private const val VISION_URL = "https://vision.googleapis.com/v1/images:annotate"
        private const val MAX_UPLOAD_PX = 1280
        private const val JPEG_QUALITY = 85
        private const val CONNECT_TIMEOUT_MS = 6000
        private const val READ_TIMEOUT_MS = 12000
    }
}
