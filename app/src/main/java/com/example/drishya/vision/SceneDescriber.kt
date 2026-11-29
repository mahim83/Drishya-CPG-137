package com.example.drishya.vision

import android.graphics.Bitmap
import android.util.Log
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * "What scene is in front of me?" — a full, Seeing-AI-style description of the camera view.
 *
 * The photo goes to the `describeScene` Cloud Function (functions/index.js), which holds
 * the OpenAI key in Secret Manager, owns the prompt, requires a signed-in user and caps
 * daily use. The app never sees the key. Pure shaping/fallback logic is in [SceneReply].
 *
 * Privacy: this sends a camera photo off the device, and only when the user asks for it.
 */
class SceneDescriber {

    sealed class Result {
        data class Success(val description: String) : Result()
        data class Failure(val reason: SceneReply.Reason) : Result()
    }

    /** SCENE: describe what's in front. READ: read the text on it, in reading order. */
    enum class Mode(val wire: String, val uploadPx: Int) {
        SCENE("scene", SceneReply.UPLOAD_MAX_PX),
        // Text needs detail: the server asks for high-detail vision, so send more pixels.
        READ("read", 1280)
    }

    /** Describes (or reads) [frame]. Does not recycle it — the caller owns the bitmap. */
    suspend fun describe(frame: Bitmap, mode: Mode = Mode.SCENE): Result {
        // Guests get an anonymous identity on first use; asking what's in front of you must
        // not depend on having made an account (see FirebaseSession).
        if (!com.example.drishya.core.FirebaseSession.ensureSignedIn()) {
            return Result.Failure(SceneReply.Reason.NOT_SIGNED_IN)
        }
        val callable = try {
            FirebaseFunctions.getInstance(FUNCTIONS_REGION)
                .getHttpsCallable(FUNCTION_NAME)
                .withTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Firebase unavailable for scene description: ${e.message}")
            return Result.Failure(SceneReply.Reason.NOT_SIGNED_IN)
        }

        val payload = hashMapOf(
            "imageBase64" to encode(frame, mode.uploadPx),
            "mimeType" to "image/jpeg",
            "mode" to mode.wire
        )
        return suspendCancellableCoroutine { cont ->
            callable.call(payload).addOnCompleteListener { task ->
                val result = if (!task.isSuccessful) {
                    val e = task.exception
                    Log.w(TAG, "Scene description failed: ${e?.message}")
                    Result.Failure(SceneReply.reasonFor((e as? FirebaseFunctionsException)?.code?.name))
                } else {
                    @Suppress("UNCHECKED_CAST")
                    val text = (task.result?.data as? Map<String, Any?>)?.get("description") as? String
                    val spoken = SceneReply.forSpeech(text.orEmpty())
                    if (spoken.isBlank()) Result.Failure(SceneReply.Reason.FAILED) else Result.Success(spoken)
                }
                if (cont.isActive) cont.resume(result)
            }
        }
    }

    /** Scales to at most [SceneReply.UPLOAD_MAX_PX] on the long side and JPEG-encodes. */
    private fun encode(frame: Bitmap, maxPx: Int): String {
        val (w, h) = SceneReply.uploadSize(frame.width, frame.height, maxPx)
        val scaled = if (w == frame.width && h == frame.height) frame
        else Bitmap.createScaledBitmap(frame, w, h, true)
        val bytes = ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            out.toByteArray()
        }
        if (scaled !== frame) scaled.recycle()
        return Base64.getEncoder().encodeToString(bytes)
    }

    private companion object {
        const val TAG = "SceneDescriber"
        const val FUNCTION_NAME = "describeScene"
        /** Must match the region in functions/index.js. */
        const val FUNCTIONS_REGION = "us-central1"
        /** The user is standing still waiting; past this, say so rather than hang. */
        const val CALL_TIMEOUT_SECONDS = 30L
        /** Plenty for a scene; every kilobyte saved is upload time on mobile data. */
        const val JPEG_QUALITY = 75
    }
}
