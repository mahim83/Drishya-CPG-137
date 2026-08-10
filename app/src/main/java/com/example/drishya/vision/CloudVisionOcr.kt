package com.example.drishya.vision

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.drishya.BuildConfig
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

    /** Same unrestricted Google key the Routes/Places clients use. */
    private val apiKey: String get() = BuildConfig.MAPS_API_KEY

    val isAvailable: Boolean get() = apiKey.isNotBlank()

    /**
     * Reads all text in [bitmap]. Blocking — call from a background thread.
     * Returns null when the request fails, so the caller can fall back.
     */
    fun read(bitmap: Bitmap): String? {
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

        val connection = URL("$VISION_URL?key=$apiKey").openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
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

    private fun parseText(json: String): String? {
        val response = JSONObject(json).optJSONArray("responses")?.optJSONObject(0) ?: return null
        response.optJSONObject("error")?.let {
            Log.w(TAG, "Vision API error: ${it.optString("message")}")
            return null
        }
        val text = response.optJSONObject("fullTextAnnotation")?.optString("text").orEmpty()
        // Signs wrap across lines; spoken aloud those breaks become confusing pauses.
        return text.replace(Regex("\\s*\\n\\s*"), ", ").trim().ifBlank { null }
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
