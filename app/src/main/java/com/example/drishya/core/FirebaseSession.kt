package com.example.drishya.core

import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * A Firebase identity for the cloud features (scene description, the assistant).
 *
 * "Continue as guest" only sets a local flag; it never signs in to Firebase. The Cloud
 * Functions need a caller identity for their daily caps, so a guest is signed in
 * anonymously on first use — the same anonymous sign-in phone login already relies on.
 */
object FirebaseSession {

    private const val TAG = "FirebaseSession"

    /** True once some Firebase user exists. Offline, disabled or unconfigured → false. */
    suspend fun ensureSignedIn(): Boolean {
        val auth = try {
            FirebaseAuth.getInstance()
        } catch (e: Exception) {
            // No FirebaseApp (missing google-services.json, mock mode).
            Log.w(TAG, "Firebase unavailable: ${e.message}")
            return false
        }
        if (auth.currentUser != null) return true
        return suspendCancellableCoroutine { cont ->
            auth.signInAnonymously().addOnCompleteListener { task ->
                if (task.isSuccessful) Log.i(TAG, "Signed in anonymously for cloud features")
                else Log.w(TAG, "Anonymous sign-in failed: ${task.exception?.message}")
                if (cont.isActive) cont.resume(task.isSuccessful)
            }
        }
    }
}
