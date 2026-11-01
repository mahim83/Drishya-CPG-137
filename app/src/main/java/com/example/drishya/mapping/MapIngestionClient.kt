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
 * Sends a floor-plan photo to OpenAI's vision model and returns the model's raw JSON map
 * description. Uses plain HttpURLConnection — same HTTP approach as the rest of the
 * codebase, no new dependencies.
 *
 * The image travels as a base64 `data:` URI inside an `image_url` content part, and JSON
 * is enforced at the API level via `response_format`, not just by prompt wording.
 *
 * The API key is supplied per call (entered once in the Map screen and held in app
 * preferences) — it is never hardcoded and never baked into the APK.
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
                request(apiKey, imageBytes, mimeType, VISION_MODEL)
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
            connection.setRequestProperty("Authorization", "Bearer $apiKey")

            val body = buildRequestBody(imageBytes, mimeType, model)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            // 429 covers both OpenAI rate limits and billing/quota exhaustion — same
            // situation from the user's point of view (wait, retry), so it must not
            // surface as a bare HTTP error they can do nothing with.
            if (code == 429) {
                return Result.Failure(FailureKind.QUOTA, "rate limit or quota reached")
            }
            if (code != 200) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                Log.w(TAG, "OpenAI HTTP $code: ${detail.take(300)}")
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
        /**
         * Cheap, fast, vision-capable chat model — plenty for reading room labels off a
         * floor-plan photo. Not a reasoning model, so no `reasoning_effort` param.
         */
        private const val VISION_MODEL = "gpt-4o-mini"

        /** Completion ceiling; see the token note in [buildRequestBody]. */
        private const val MAX_COMPLETION_TOKENS = 4096

        private fun endpointFor(@Suppress("UNUSED_PARAMETER") model: String) =
            "https://api.openai.com/v1/chat/completions"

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

        /** Builds the chat-completions request. Visible for tests. */
        fun buildRequestBody(
            imageBytes: ByteArray,
            mimeType: String,
            model: String = VISION_MODEL
        ): String {
            // OpenAI takes the image as a data: URI in an image_url part, not as a separate
            // inline_data blob the way Gemini did.
            val encoded = Base64.getEncoder().encodeToString(imageBytes)
            val imagePart = JSONObject()
                .put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:$mimeType;base64,$encoded"))
            val textPart = JSONObject()
                .put("type", "text")
                .put("text", SYSTEM_PROMPT)
            val message = JSONObject()
                .put("role", "user")
                .put("content", JSONArray().put(textPart).put(imagePart))
            return JSONObject()
                .put("model", model)
                .put("messages", JSONArray().put(message))
                // JSON enforced by the API, so a stray sentence can't break parsing.
                .put("response_format", JSONObject().put("type", "json_object"))
                .put("temperature", 0.1) // map extraction wants determinism, not creativity
                .put("max_tokens", MAX_COMPLETION_TOKENS)
                .toString()
        }

        /** Pulls the model's text out of the chat-completions envelope. Visible for tests. */
        fun extractModelText(responseBody: String): String? {
            return try {
                JSONObject(responseBody)
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
            } catch (e: Exception) {
                null
            }
        }
    }
}
