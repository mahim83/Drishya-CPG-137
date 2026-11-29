package com.example.drishya.assistant

import android.util.Log
import com.example.drishya.core.FirebaseSession
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Asks the `askAssistant` Cloud Function a spoken general question. The OpenAI key, the
 * instructions and the daily cap all live on the server; the model searches the web
 * itself when a question needs current information.
 */
class AssistantClient {

    sealed class Result {
        data class Success(val answer: String) : Result()
        data class Failure(val reason: AssistantReply.Reason) : Result()
    }

    suspend fun ask(question: String, history: List<Pair<String, String>>): Result {
        if (!FirebaseSession.ensureSignedIn()) return Result.Failure(AssistantReply.Reason.NOT_SIGNED_IN)
        val callable = try {
            FirebaseFunctions.getInstance(FUNCTIONS_REGION)
                .getHttpsCallable(FUNCTION_NAME)
                .withTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Firebase unavailable for the assistant: ${e.message}")
            return Result.Failure(AssistantReply.Reason.NOT_SIGNED_IN)
        }
        val payload = hashMapOf(
            "question" to question,
            "history" to history.map { (role, text) -> hashMapOf("role" to role, "text" to text) }
        )
        return suspendCancellableCoroutine { cont ->
            callable.call(payload).addOnCompleteListener { task ->
                val result = if (!task.isSuccessful) {
                    val e = task.exception
                    Log.w(TAG, "Assistant call failed: ${e?.message}")
                    Result.Failure(AssistantReply.reasonFor((e as? FirebaseFunctionsException)?.code?.name))
                } else {
                    @Suppress("UNCHECKED_CAST")
                    val raw = (task.result?.data as? Map<String, Any?>)?.get("answer") as? String
                    val spoken = AssistantReply.forSpeech(raw.orEmpty())
                    if (spoken.isBlank()) Result.Failure(AssistantReply.Reason.FAILED) else Result.Success(spoken)
                }
                if (cont.isActive) cont.resume(result)
            }
        }
    }

    private companion object {
        const val TAG = "AssistantClient"
        const val FUNCTION_NAME = "askAssistant"
        /** Must match the region in functions/index.js. */
        const val FUNCTIONS_REGION = "us-central1"
        /** Web search answers can take ~8 s; past this, the user hears a failure, not silence. */
        const val CALL_TIMEOUT_SECONDS = 30L
    }
}
