package com.example.drishya.mapping

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Sends a floor-plan photo to the Gemini 2.5 Flash API (free tier) and returns the
 * model's raw JSON map description. Uses plain HttpURLConnection — same HTTP approach
 * as the rest of the codebase, no new dependencies.
 *
 * The API key is supplied per call (entered once in the Map screen and held in app
 * preferences) — it is never hardcoded and never baked into the APK. JSON output is
 * enforced at the API level via response_mime_type, not just by prompt wording.
 *
 * Privacy note: this is the one feature that sends data (the floor-plan photo) off the
 * device; the rest of Drishya's navigation is fully offline. Used only during setup.
 */
class MapIngestionClient {

    private val TAG = "MapIngestionClient"
    private val scope = CoroutineScope(Dispatchers.IO)

    sealed class Result {
        /** The model's JSON text — still needs MapSchemaTranslator + validation. */
        data class Success(val rawModelJson: String) : Result()
        data class Failure(val kind: FailureKind, val detail: String) : Result()
    }

    enum class FailureKind {
        /** No connection / timeout — retry when online. */
        NETWORK,
        /** Key rejected or other HTTP failure. */
        HTTP,
        /** Free-tier rate limit hit — wait a minute and retry. */
        QUOTA,
        /** The model returned nothing usable. */
        EMPTY_RESPONSE
    }

    /**
     * Uploads [imageBytes] (JPEG or PNG) and delivers the model's response on a
     * background thread. The caller translates + validates before installing anything.
     */
    fun ingestFloorPlan(
        apiKey: String,
        imageBytes: ByteArray,
        mimeType: String = "image/jpeg",
        onResult: (Result) -> Unit
    ) {
        scope.launch {
            val result = try {
                var r = request(apiKey, imageBytes, mimeType, PRIMARY_MODEL)
                // Model names rotate (verified live: gemini-2.5-flash 404s for new keys).
                // The "-latest" alias should always work; if it ever doesn't, retry once
                // on a pinned current model before surfacing an error.
                if (r is Result.Failure && r.kind == FailureKind.HTTP && r.detail.contains("404")) {
                    Log.w(TAG, "$PRIMARY_MODEL unavailable — retrying with $FALLBACK_MODEL")
                    r = request(apiKey, imageBytes, mimeType, FALLBACK_MODEL)
                }
                r
            } catch (e: Exception) {
                Log.w(TAG, "Floor plan ingestion failed: ${e.message}")
                Result.Failure(FailureKind.NETWORK, e.message ?: "network error")
            }
            onResult(result)
        }
    }

    private fun request(apiKey: String, imageBytes: ByteArray, mimeType: String, model: String): Result {
        val connection = URL(endpointFor(model)).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000 // vision calls are slow; give the model time
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            // Key goes in a header, not the URL, so it never lands in request logs.
            connection.setRequestProperty("x-goog-api-key", apiKey)

            val body = buildRequestBody(imageBytes, mimeType)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            if (code == 429) {
                return Result.Failure(FailureKind.QUOTA, "free-tier rate limit reached")
            }
            if (code != 200) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                Log.w(TAG, "Gemini HTTP $code: ${detail.take(300)}")
                return Result.Failure(FailureKind.HTTP, "HTTP $code")
            }

            val responseBody = connection.inputStream.bufferedReader().use { it.readText() }
            val modelText = extractModelText(responseBody)
            return if (modelText.isNullOrBlank()) {
                Result.Failure(FailureKind.EMPTY_RESPONSE, "model returned no content")
            } else {
                Result.Success(modelText)
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        // "-latest" alias tracks Google's current flash model, so retired model names
        // (the fate of gemini-2.5-flash, verified live 2026-07) can't break ingestion.
        private const val PRIMARY_MODEL = "gemini-flash-latest"
        private const val FALLBACK_MODEL = "gemini-3.5-flash"

        private fun endpointFor(model: String) =
            "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

        /**
         * The exact ingestion prompt (per spec), extended with an aliases request so the
         * generated map plugs straight into Drishya's voice-command matching.
         */
        val SYSTEM_PROMPT = """
            Analyze this indoor floor plan image. Identify the positions of all rooms based on their text labels. Create an interactive indoor navigation graph mapping walkable pathways through corridors. You must output your response strictly as a single, valid JSON object matching the following schema structure, with no markdown code blocks, no backticks, and no extra conversational text:
            {
              "nodes": [
                { "id": "ROOM_NAME", "x": 0.0, "y": 0.0, "displayName": "Clean Name", "type": "landmark|junction" }
              ],
              "edges": [
                { "from": "NODE_ID_1", "to": "NODE_ID_2" }
              ]
            }
            Scale coordinate values smoothly relative to the image bounds (e.g., using a 0.0 to 20.0 meter scale framework).
            COORDINATE ORIENTATION RULE: coordinates must always follow IMAGE PIXEL orientation — x increases toward the RIGHT edge of the image, and y increases toward the BOTTOM of the image. Ignore any coordinate numbers, axes, or labels printed inside the image itself; derive positions purely from where rooms appear in the picture.
            Additionally, each landmark node may include an "aliases" array of common spoken synonyms for that room (for example ["TOILET","RESTROOM"] for a washroom). Junction nodes are corridor intersections without labels.
        """.trimIndent()

        /** Builds the generateContent request. Visible for tests. */
        fun buildRequestBody(imageBytes: ByteArray, mimeType: String): String {
            val imagePart = JSONObject().put(
                "inline_data",
                JSONObject()
                    .put("mime_type", mimeType)
                    .put("data", Base64.getEncoder().encodeToString(imageBytes))
            )
            val textPart = JSONObject().put("text", SYSTEM_PROMPT)
            val contents = JSONArray().put(
                JSONObject().put("parts", JSONArray().put(textPart).put(imagePart))
            )
            val generationConfig = JSONObject()
                .put("response_mime_type", "application/json") // JSON enforced by the API
                .put("temperature", 0.1) // map extraction wants determinism, not creativity
            return JSONObject()
                .put("contents", contents)
                .put("generationConfig", generationConfig)
                .toString()
        }

        /** Pulls the model's text out of the generateContent envelope. Visible for tests. */
        fun extractModelText(responseBody: String): String? {
            return try {
                JSONObject(responseBody)
                    .getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                    .getJSONObject(0)
                    .getString("text")
            } catch (e: Exception) {
                null
            }
        }
    }
}
