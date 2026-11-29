package com.example.drishya.mapping

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Sends a floor-plan photo to the `ingestFloorPlan` Cloud Function (functions/index.js),
 * which runs it through OpenAI's vision model and returns the model's raw JSON map
 * description.
 *
 * Why a Cloud Function and not OpenAI directly: the app used to carry the OpenAI key in
 * BuildConfig, and anything in an APK can be extracted by unzipping it. The key now lives in
 * Google Secret Manager on the server; the function also owns the prompt and model, requires
 * a signed-in Firebase user, and caps each account at a small number of reads per day.
 *
 * Privacy note: this is the one feature that sends data (the floor-plan photo) off the
 * device; the rest of Drishya's navigation is fully offline. Used only during setup.
 */
class MapIngestionClient {

    private val TAG = "MapIngestionClient"

    sealed class Result {
        /** The model's JSON text — still needs MapSchemaTranslator + validation. */
        data class Success(val rawModelJson: String) : Result()
        data class Failure(val kind: FailureKind, val detail: String) : Result()
    }

    enum class FailureKind {
        /** No connection / timeout / AI service down — retry when online. */
        NETWORK,
        /** Request rejected for some other reason (server misconfigured, bad image…). */
        HTTP,
        /** Rate limit, OpenAI quota, or this account's daily allowance — wait and retry. */
        QUOTA,
        /** The model returned nothing usable. */
        EMPTY_RESPONSE,
        /** No signed-in Firebase user (or Firebase isn't set up) — the function requires one. */
        NOT_SIGNED_IN
    }

    /**
     * Uploads [imageBytes] (JPEG or PNG) and delivers the result on the main thread (Firebase
     * task listeners run there). The caller translates + validates before installing anything.
     */
    fun ingestFloorPlan(
        imageBytes: ByteArray,
        mimeType: String = "image/jpeg",
        onResult: (Result) -> Unit
    ) {
        val callable = try {
            // Both getInstance calls throw if FirebaseApp never initialised (offline/mock
            // mode, missing google-services.json). That is a "can't sign in" situation, not
            // a crash.
            if (FirebaseAuth.getInstance().currentUser == null) {
                onResult(Result.Failure(FailureKind.NOT_SIGNED_IN, "not signed in"))
                return
            }
            FirebaseFunctions.getInstance(FUNCTIONS_REGION)
                .getHttpsCallable(FUNCTION_NAME)
                .withTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Firebase unavailable for ingestion: ${e.message}")
            onResult(Result.Failure(FailureKind.NOT_SIGNED_IN, "Firebase is not configured"))
            return
        }

        val payload = hashMapOf(
            "imageBase64" to Base64.getEncoder().encodeToString(imageBytes),
            "mimeType" to mimeType
        )
        callable.call(payload).addOnCompleteListener { task ->
            if (!task.isSuccessful) {
                val e = task.exception
                Log.w(TAG, "Floor plan ingestion failed: ${e?.message}")
                val code = (e as? FirebaseFunctionsException)?.code?.name
                onResult(Result.Failure(failureFor(code), e?.message ?: "request failed"))
                return@addOnCompleteListener
            }
            @Suppress("UNCHECKED_CAST")
            val content = (task.result?.data as? Map<String, Any?>)?.get("content") as? String
            onResult(
                if (content.isNullOrBlank()) {
                    Result.Failure(FailureKind.EMPTY_RESPONSE, "model returned no content")
                } else {
                    Result.Success(content)
                }
            )
        }
    }

    companion object {
        private const val FUNCTION_NAME = "ingestFloorPlan"
        /** Must match the region in functions/index.js (and FirebaseManager). */
        private const val FUNCTIONS_REGION = "us-central1"
        /**
         * Vision calls are slow (10–40 s is normal). The function itself allows 120 s and
         * gives OpenAI 100 s; 90 s here means the user hears a failure rather than waiting
         * on a hung request forever.
         */
        private const val CALL_TIMEOUT_SECONDS = 90L

        /**
         * Maps a [FirebaseFunctionsException.Code] name (null for non-Firebase errors, e.g.
         * no network at all) to what the user can do about it. Takes the name rather than the
         * enum so it stays a pure JVM-testable function. Visible for tests.
         */
        fun failureFor(codeName: String?): FailureKind = when (codeName) {
            null, "UNAVAILABLE", "DEADLINE_EXCEEDED", "CANCELLED", "UNKNOWN" -> FailureKind.NETWORK
            "RESOURCE_EXHAUSTED" -> FailureKind.QUOTA
            "UNAUTHENTICATED", "PERMISSION_DENIED" -> FailureKind.NOT_SIGNED_IN
            else -> FailureKind.HTTP
        }
    }
}
