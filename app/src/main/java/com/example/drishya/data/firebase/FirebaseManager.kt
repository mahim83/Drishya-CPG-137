package com.example.drishya.data.firebase

import android.content.Context
import android.util.Log
import com.example.drishya.BuildConfig
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

// Direct Firebase imports
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.PhoneAuthProvider
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.PhoneAuthOptions
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.FirebaseException
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.functions.FirebaseFunctions

/**
 * Data class representing a navigation event log.
 */
data class SessionLog(
    val id: String,
    val timestamp: String,
    val type: String,
    val description: String,
    val isSynced: Boolean
)

/**
 * Singleton-style Manager that wraps Firebase Authentication and Firestore Database.
 * Includes a robust Mock Mode fallback if Firebase is not configured (e.g. missing google-services.json).
 */
class FirebaseManager(private val context: Context) {

    companion object {
        private const val TAG = "FirebaseManager"

        /** Must match the region the accountExists function is deployed to. */
        private const val FUNCTIONS_REGION = "us-central1"
    }

    // Flag representing whether Firebase is active or running in offline Mock mode
    var isFirebaseLive by mutableStateOf(false)
        private set

    // Auth States
    var isLoggedIn by mutableStateOf(false)
        private set

    var currentUserEmail by mutableStateOf<String?>(null)
        private set

    var currentUserUid by mutableStateOf<String?>(null)
        private set

    var isGuestUser by mutableStateOf(false)
        private set

    var isEmailVerified by mutableStateOf(false)
        private set

    var currentUserName by mutableStateOf<String?>(null)
        private set

    var currentUserPhone by mutableStateOf<String?>(null)
        private set

    // Internal log tracking
    private val _logs = MutableStateFlow<List<SessionLog>>(emptyList())
    val logs: StateFlow<List<SessionLog>> = _logs.asStateFlow()

    // Firestore & Auth Direct instances
    var firebaseAuth: FirebaseAuth? = null
    private var firestoreDb: FirebaseFirestore? = null

    // ── Phone verification (Firebase Phone Auth only) ──
    // The Twilio and MSG91 fallbacks were removed: they existed because Spark-plan
    // Firebase phone auth was unavailable, and each shipped a third-party SMS credential
    // inside the APK. On Blaze, Firebase Phone Auth is the single supported path.
    private var verificationId: String? = null

    /** Resend token from the last codeSent, so "resend" is a real resend, not a new session. */
    private var resendToken: PhoneAuthProvider.ForceResendingToken? = null

    /** The number the active verification session belongs to. */
    private var pendingPhoneNumber: String? = null

    init {
        detectAndInitializeFirebase()
    }

    private fun detectAndInitializeFirebase() {
        try {
            if (FirebaseApp.getApps(context).isNotEmpty()) {
                firebaseAuth = FirebaseAuth.getInstance()
                firestoreDb = FirebaseFirestore.getInstance()
                isFirebaseLive = true
                Log.i(TAG, "Firebase initialized successfully. Live Cloud Sync Active.")
                checkCurrentAuthState()
            } else {
                Log.w(TAG, "Firebase Apps list empty. Initializing in OFFLINE MOCK MODE.")
                isFirebaseLive = false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Firebase is not configured or libraries are missing (${e.localizedMessage}). Running in OFFLINE MOCK MODE.")
            isFirebaseLive = false
        }
    }

    private fun checkCurrentAuthState() {
        if (!isFirebaseLive) {
            isEmailVerified = true
            return
        }
        try {
            val auth = firebaseAuth ?: return
            val firebaseUser = auth.currentUser
            
            if (firebaseUser != null) {
                isLoggedIn = true
                isGuestUser = false
                val emailVal = firebaseUser.email
                val phoneVal = firebaseUser.phoneNumber
                
                isEmailVerified = firebaseUser.isEmailVerified
                
                currentUserEmail = when {
                    !emailVal.isNullOrBlank() -> emailVal
                    !phoneVal.isNullOrBlank() -> phoneVal
                    else -> "authenticated_user"
                }
                currentUserUid = firebaseUser.uid
                Log.d(TAG, "User automatically logged in: $currentUserEmail, verified: $isEmailVerified")
                fetchUserProfile()
            } else {
                isLoggedIn = false
                currentUserEmail = null
                currentUserUid = null
                isEmailVerified = false
                currentUserName = null
                currentUserPhone = null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking authentication status: ${e.localizedMessage}")
        }
    }

    /**
     * Fetches user profile information (Name and Phone) from Firestore.
     */
    fun fetchUserProfile(onComplete: ((Boolean) -> Unit)? = null) {
        val uid = currentUserUid ?: run {
            onComplete?.invoke(false)
            return
        }
        if (!isFirebaseLive) {
            currentUserName = "Mock User"
            currentUserPhone = "+15550199"
            onComplete?.invoke(true)
            return
        }

        try {
            val db = firestoreDb ?: run {
                onComplete?.invoke(false)
                return
            }
            db.collection("users").document(uid).get()
                .addOnCompleteListener { task ->
                    var exists = false
                    if (task.isSuccessful) {
                        val documentSnapshot = task.result
                        if (documentSnapshot != null && documentSnapshot.exists()) {
                            exists = true
                            val data = documentSnapshot.data
                            if (data != null) {
                                currentUserName = data["name"] as? String
                                currentUserPhone = data["phone"] as? String
                                Log.d(TAG, "Profile loaded: Name=$currentUserName, Phone=$currentUserPhone")
                            }
                        }
                    } else {
                        Log.e(TAG, "Failed to fetch user profile: ${task.exception?.localizedMessage}")
                    }
                    onComplete?.invoke(exists)
                }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch user profile: ${e.localizedMessage}")
            onComplete?.invoke(false)
        }
    }

    /**
     * Signs in a user using email and password.
     */
    fun loginUser(email: String, password: String, onResult: (Boolean, String) -> Unit) {
        if (!isFirebaseLive) {
            // Mock authentication success
            if (email.contains("@") && password.length >= 6) {
                isLoggedIn = true
                isGuestUser = false
                currentUserEmail = email
                currentUserUid = "mock_uid_${email.hashCode()}"
                isEmailVerified = !email.contains("verify")
                Log.d(TAG, "[MOCK] Logged in: $email, verified: $isEmailVerified")
                onResult(true, "Successfully logged in (Offline Mock Mode)")
            } else {
                onResult(false, "Invalid email format or password too short (min 6 characters)")
            }
            return
        }

        try {
            // Every exit from here MUST answer the caller. A bare `return` left the sign-in
            // screen's spinner running forever with nothing spoken and no error shown —
            // and the person using this app cannot see that it has stalled.
            val auth = firebaseAuth ?: return onResult(false, "Authentication service is unavailable.")
            auth.signInWithEmailAndPassword(email, password)
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        isLoggedIn = true
                        isGuestUser = false
                        checkCurrentAuthState()
                        onResult(true, "Authentication successful")
                    } else {
                        onResult(false, task.exception?.localizedMessage ?: "Authentication failed")
                    }
                }
        } catch (e: Exception) {
            onResult(false, "Firebase Auth Error: ${e.localizedMessage}")
        }
    }

    /**
     * Registers a new user using email and password.
     */
    fun signUpUser(email: String, password: String, onResult: (Boolean, String) -> Unit) {
        if (!isFirebaseLive) {
            // Mock registration success
            if (email.contains("@") && password.length >= 6) {
                isLoggedIn = true
                isGuestUser = false
                currentUserEmail = email
                currentUserUid = "mock_uid_${email.hashCode()}"
                isEmailVerified = !email.contains("verify")
                Log.d(TAG, "[MOCK] Registered & logged in: $email, verified: $isEmailVerified")
                onResult(true, "Successfully registered (Offline Mock Mode)")
            } else {
                onResult(false, "Invalid email format or password too short (min 6 characters)")
            }
            return
        }

        try {
            val auth = firebaseAuth ?: return onResult(false, "Authentication service is unavailable.")
            auth.createUserWithEmailAndPassword(email, password)
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        isLoggedIn = true
                        isGuestUser = false
                        checkCurrentAuthState()
                        onResult(true, "User created successfully")
                    } else {
                        onResult(false, task.exception?.localizedMessage ?: "Registration failed")
                    }
                }
        } catch (e: Exception) {
            onResult(false, "Firebase Sign Up Error: ${e.localizedMessage}")
        }
    }

    /**
     * Sends a password reset link to the specified email address.
     */
    fun sendPasswordResetEmail(email: String, onResult: (Boolean, String) -> Unit) {
        if (!isFirebaseLive) {
            if (email.contains("@")) {
                Log.d(TAG, "[MOCK] Password reset link sent to: $email")
                onResult(true, "Password reset email sent (Offline Mock Mode)")
            } else {
                onResult(false, "Invalid email format")
            }
            return
        }

        try {
            val auth = firebaseAuth ?: return onResult(false, "Authentication service is unavailable.")
            auth.sendPasswordResetEmail(email)
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        onResult(true, "Password reset email sent successfully.")
                    } else {
                        onResult(false, task.exception?.localizedMessage ?: "Failed to send reset email.")
                    }
                }
        } catch (e: Exception) {
            onResult(false, "Firebase Reset Password Error: ${e.localizedMessage}")
        }
    }

    /**
     * Normalizes a phone number to standard E.164 format.
     * Strips whitespace, dashes, parentheses.
     * If starts with +, leaves it.
     * If 10 digits, prepends +91 (default to India country code).
     * Otherwise prepends +.
     */
    fun normalizePhoneNumber(phone: String): String {
        val clean = phone.replace(Regex("[^0-9+]"), "")
        return when {
            clean.isBlank() -> ""
            clean.startsWith("+") -> clean
            clean.length == 10 -> "+91$clean"
            else -> "+$clean"
        }
    }

    /**
     * Checks if the email is already registered in Firestore.
     */
    /**
     * Asks the accountExists Cloud Function whether an email or phone is already taken.
     *
     * These checks run BEFORE anyone is signed in, so doing them client-side meant querying
     * the users collection unauthenticated — which forced `allow read: if true` on /users
     * and left every user's name, email and phone readable by anyone with the project id.
     * The function runs the same query with admin credentials and returns booleans only, so
     * the collection can now be locked to its owner.
     *
     * On any failure this reports NOT taken. That is the deliberate direction: a false
     * "already registered" blocks a legitimate person from signing up at all, whereas a
     * missed duplicate is caught moments later by Firebase Auth itself, which enforces
     * uniqueness regardless of what this says.
     */
    private fun checkAccountExists(
        email: String? = null,
        phone: String? = null,
        excludeUid: String? = null,
        onResult: (emailTaken: Boolean, phoneTaken: Boolean) -> Unit
    ) {
        if (!isFirebaseLive) {
            // Offline mock mode keeps its old canned answers so the signup UI stays testable.
            onResult(
                email?.contains("exists") == true,
                phone?.let { it.contains("999") || it == "+15550199" } == true
            )
            return
        }

        val payload = hashMapOf<String, Any>()
        email?.takeIf { it.isNotBlank() }?.let { payload["email"] = it.trim().lowercase() }
        phone?.takeIf { it.isNotBlank() }?.let { payload["phone"] = it }
        excludeUid?.takeIf { it.isNotBlank() }?.let { payload["excludeUid"] = it }
        if (payload.isEmpty()) {
            onResult(false, false)
            return
        }

        FirebaseFunctions.getInstance(FUNCTIONS_REGION)
            .getHttpsCallable("accountExists")
            .call(payload)
            .addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    Log.e(TAG, "accountExists failed", task.exception)
                    onResult(false, false)
                    return@addOnCompleteListener
                }
                @Suppress("UNCHECKED_CAST")
                val data = task.result?.data as? Map<String, Any?>
                onResult(
                    data?.get("emailTaken") as? Boolean ?: false,
                    data?.get("phoneTaken") as? Boolean ?: false
                )
            }
    }

    fun checkEmailExists(email: String, onResult: (Boolean) -> Unit) {
        val cleanEmail = email.trim().lowercase()
        if (cleanEmail.isBlank()) {
            onResult(false)
            return
        }
        checkAccountExists(email = cleanEmail) { emailTaken, _ -> onResult(emailTaken) }
    }

    fun checkPhoneExists(phone: String, onResult: (Boolean) -> Unit) {
        val normalized = normalizePhoneNumber(phone)
        if (normalized.isBlank()) {
            onResult(false)
            return
        }
        checkAccountExists(phone = normalized) { _, phoneTaken -> onResult(phoneTaken) }
    }

    /**
     * Like [checkPhoneExists], but ignores the given user's own document — used when an
     * existing user edits their profile and must not be told their own number is taken.
     */
    fun checkPhoneExistsExcludingUser(phone: String, excludeUid: String, onResult: (Boolean) -> Unit) {
        val normalized = normalizePhoneNumber(phone)
        if (normalized.isBlank()) {
            onResult(false)
            return
        }
        checkAccountExists(phone = normalized, excludeUid = excludeUid) { _, phoneTaken ->
            onResult(phoneTaken)
        }
    }

    /**
     * Fetches user profile info by phone number.
     */
    fun fetchProfileByPhone(phone: String, onResult: (org.json.JSONObject?) -> Unit) {
        val normalized = normalizePhoneNumber(phone)
        if (normalized.isBlank()) {
            onResult(null)
            return
        }
        if (!isFirebaseLive) {
            if (normalized.contains("999") || normalized == "+15550199") {
                val json = org.json.JSONObject().apply {
                    put("uid", "mock_uid_${normalized.hashCode()}")
                    put("name", "Mock Phone User")
                    put("email", "mock_${normalized.replace("+", "")}@example.com")
                    put("phone", normalized)
                }
                onResult(json)
            } else {
                onResult(null)
            }
            return
        }
        val db = firestoreDb ?: return onResult(null)
        db.collection("users")
            .whereEqualTo("phone", normalized)
            .get()
            .addOnCompleteListener { task ->
                if (task.isSuccessful && task.result != null && !task.result.isEmpty) {
                    val doc = task.result.documents[0]
                    val json = org.json.JSONObject().apply {
                        put("uid", doc.id)
                        put("name", doc.getString("name"))
                        put("email", doc.getString("email"))
                        put("phone", doc.getString("phone"))
                    }
                    onResult(json)
                } else {
                    onResult(null)
                }
            }
    }

    /**
     * Initiates Firebase Phone Auth: sends an SMS verification OTP to [phoneNumber].
     *
     * [onAutoVerified] fires on Android's instant/auto-retrieval path — Play Services
     * reads the SMS itself and completes verification with no code entry. The UI must
     * close its OTP dialog and continue the flow when this fires, otherwise the user is
     * left staring at a code box for an SMS that was already consumed.
     *
     * [forceResend] uses the stored resend token so "Resend code" is a genuine resend
     * rather than a brand-new verification session.
     */
    fun sendOtpCode(
        phoneNumber: String,
        activity: android.app.Activity,
        forceResend: Boolean = false,
        onAutoVerified: (() -> Unit)? = null,
        onResult: (Boolean, String) -> Unit
    ) {
        if (!isFirebaseLive) {
            // Offline mock: no SMS provider, fixed code so the flow stays testable.
            verificationId = "mock_verification_id_${phoneNumber.hashCode()}"
            pendingPhoneNumber = phoneNumber
            onResult(true, "Mock code sent to $phoneNumber. Use code '123456' to verify.")
            return
        }

        val auth = firebaseAuth
        if (auth == null) {
            onResult(false, "Authentication service is unavailable. Check your connection.")
            return
        }

        try {
            pendingPhoneNumber = phoneNumber
            val callbacks = object : PhoneAuthProvider.OnVerificationStateChangedCallbacks() {
                override fun onVerificationCompleted(credential: PhoneAuthCredential) {
                    // Auto-retrieval succeeded: no code entry needed.
                    Log.i(TAG, "Phone auth auto-verified without manual code entry")
                    completePhoneCredential(credential) { success, message ->
                        onResult(success, message)
                        if (success) onAutoVerified?.invoke()
                    }
                }

                override fun onVerificationFailed(e: FirebaseException) {
                    Log.e(TAG, "Firebase Phone Auth failed: ${e.localizedMessage}")
                    onResult(false, describePhoneAuthError(e))
                }

                override fun onCodeSent(
                    newVerificationId: String,
                    token: PhoneAuthProvider.ForceResendingToken
                ) {
                    this@FirebaseManager.verificationId = newVerificationId
                    this@FirebaseManager.resendToken = token
                    onResult(true, "Verification code sent to $phoneNumber.")
                }
            }

            val options = PhoneAuthOptions.newBuilder(auth)
                .setPhoneNumber(phoneNumber)
                .setTimeout(60L, TimeUnit.SECONDS)
                .setActivity(activity)
                .setCallbacks(callbacks)
                .apply {
                    val token = resendToken
                    if (forceResend && token != null) setForceResendingToken(token)
                }
                .build()

            PhoneAuthProvider.verifyPhoneNumber(options)
        } catch (e: Exception) {
            Log.e(TAG, "Firebase Phone Auth error: ${e.localizedMessage}")
            onResult(false, "Could not start phone verification: ${e.localizedMessage}")
        }
    }

    /**
     * Turns a Firebase phone-auth exception into something a user can act on. The raw
     * messages are developer-facing ("BILLING_NOT_ENABLED", reCAPTCHA internals) and are
     * useless — or alarming — read aloud to a blind user.
     */
    private fun describePhoneAuthError(e: FirebaseException): String {
        val raw = e.localizedMessage ?: ""
        return when {
            raw.contains("INVALID_PHONE_NUMBER", true) || raw.contains("invalid format", true) ->
                "That phone number doesn't look right. Include the country code, like +91."
            raw.contains("TOO_MANY_REQUESTS", true) || raw.contains("quota", true) ->
                "Too many attempts from this device. Please wait a while and try again."
            raw.contains("BILLING_NOT_ENABLED", true) ->
                "SMS verification is not enabled on this project yet."
            raw.contains("app-not-authorized", true) || raw.contains("APP_NOT_VERIFIED", true) ->
                "This app build isn't authorized for SMS. Its SHA-1 fingerprint must be " +
                    "registered in the Firebase project."
            raw.contains("network", true) ->
                "No network connection. Connect to the internet and try again."
            else -> raw.ifBlank { "Could not send the verification code. Please try again." }
        }
    }

    /**
     * Verifies the 6-digit OTP code entered by the user.
     */
    fun verifyOtpCode(otpCode: String, onResult: (Boolean, String) -> Unit) {
        if (otpCode.length != 6 || otpCode.any { !it.isDigit() }) {
            onResult(false, "Enter the 6-digit code from the SMS.")
            return
        }

        if (!isFirebaseLive) {
            // Mock OTP success
            if (otpCode == "123456") {
                currentUserPhone = pendingPhoneNumber ?: ""
                onResult(true, "Phone number successfully verified (Offline Mock Mode).")
            } else {
                onResult(false, "Invalid verification code.")
            }
            return
        }

        val verificationId = this.verificationId
        if (verificationId == null) {
            onResult(false, "No active phone verification session found.")
            return
        }

        val credential = try {
            PhoneAuthProvider.getCredential(verificationId, otpCode)
        } catch (e: Exception) {
            onResult(false, "Failed to verify verification code: ${e.localizedMessage}")
            return
        }
        completePhoneCredential(credential, onResult)
    }

    /**
     * Consumes a verified phone credential. Shared by manual code entry and by the
     * auto-retrieval path, so both behave identically.
     *
     * If a user is already signed in, the phone is LINKED to that account (rather than
     * replacing the session). If not, this is a pure phone-ownership proof used during
     * registration — the temporary session is signed out again so the caller's own
     * sign-up flow decides what account the user ends up in.
     */
    private fun completePhoneCredential(
        credential: PhoneAuthCredential,
        onResult: (Boolean, String) -> Unit
    ) {
        try {
            val currentUser = firebaseAuth?.currentUser
            if (currentUser != null) {
                // Link credential to existing session to avoid clobbering
                currentUser.linkWithCredential(credential)
                    .addOnCompleteListener { task ->
                        if (task.isSuccessful) {
                            currentUserPhone = currentUser.phoneNumber ?: ""
                            checkCurrentAuthState()
                            onResult(true, "Phone number successfully verified and linked to your account.")
                        } else {
                            val errorCode = (task.exception as? com.google.firebase.auth.FirebaseAuthException)?.errorCode
                            if (errorCode == "ERROR_CREDENTIAL_ALREADY_IN_USE" ||
                                errorCode == "ERROR_EMAIL_ALREADY_IN_USE" ||
                                task.exception?.message?.contains("already") == true) {
                                checkCurrentAuthState()
                                onResult(true, "Phone number is already linked to this account.")
                            } else {
                                onResult(false, task.exception?.localizedMessage ?: "Failed to link phone number.")
                            }
                        }
                    }
            } else {
                firebaseAuth?.signInWithCredential(credential)
                    ?.addOnCompleteListener { task ->
                        if (task.isSuccessful) {
                            // Ownership proven; the caller's flow creates the real account.
                            currentUserPhone = task.result?.user?.phoneNumber
                                ?: pendingPhoneNumber ?: ""
                            firebaseAuth?.signOut()
                            onResult(true, "Phone number successfully verified.")
                        } else {
                            onResult(false, task.exception?.localizedMessage ?: "Failed to verify phone number.")
                        }
                    }
                    ?: run {
                        onResult(false, "Firebase Auth not available.")
                    }
            }
        } catch (e: Exception) {
            onResult(false, "Failed to verify verification code: ${e.localizedMessage}")
        }
    }

    /**
     * Authenticates the user with a Google Sign-In ID Token.
     */
    fun signInWithGoogleToken(idToken: String, onResult: (Boolean, String) -> Unit) {
        if (!isFirebaseLive) {
            isLoggedIn = true
            isGuestUser = false
            currentUserEmail = "google_user@example.com"
            currentUserUid = "mock_google_uid_${idToken.hashCode()}"
            onResult(true, "Successfully signed in via Google (Offline Mock Mode)")
            return
        }

        try {
            val credential = GoogleAuthProvider.getCredential(idToken, null)
            signInWithCredentialObject(credential, onResult)
        } catch (e: Exception) {
            onResult(false, "Failed to compile Google Credential: ${e.localizedMessage}")
        }
    }

    private fun signInWithCredentialObject(credential: AuthCredential, onResult: (Boolean, String) -> Unit) {
        try {
            val auth = firebaseAuth ?: return onResult(false, "Authentication service is unavailable.")
            auth.signInWithCredential(credential)
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        isLoggedIn = true
                        isGuestUser = false
                        checkCurrentAuthState()
                        onResult(true, "Authentication successful")
                    } else {
                        onResult(false, task.exception?.localizedMessage ?: "Failed to sign in with credential")
                    }
                }
        } catch (e: Exception) {
            onResult(false, "Sign-in with credential failed: ${e.localizedMessage}")
        }
    }

    /**
     * Signs out the current user.
     */
    fun signOut() {
        if (isFirebaseLive) {
            try {
                firebaseAuth?.signOut()
            } catch (e: Exception) {
                Log.e(TAG, "Error executing Firebase signOut: ${e.localizedMessage}")
            }
        }
        isLoggedIn = false
        isGuestUser = false
        currentUserEmail = null
        currentUserUid = null
        currentUserName = null
        currentUserPhone = null
        _logs.value = emptyList() // clear session history on logout
        Log.d(TAG, "Logged out user session")
    }

    /**
     * Continues navigation as a guest without authenticating.
     */
    fun continueAsGuest() {
        isLoggedIn = false
        isGuestUser = true
        currentUserEmail = "Guest User"
        currentUserUid = "guest_session_user"
        Log.d(TAG, "Continued session as guest")
    }

    /**
     * Appends a telemetry/vision log event.
     */
    fun addLog(type: String, description: String) {
        val sdf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val formattedTime = sdf.format(Date())
        val newLog = SessionLog(
            id = "log_${System.currentTimeMillis()}_${(100..999).random()}",
            timestamp = formattedTime,
            type = type,
            description = description,
            isSynced = false
        )
        
        _logs.value = listOf(newLog) + _logs.value // Prepend latest log
        Log.d(TAG, "Recorded navigation log: [$type] $description")
    }

    /**
     * Syncs all local un-synced logs to Cloud Firestore.
     */
    fun syncLogsToCloud(onResult: (Boolean, String) -> Unit) {
        val unsyncedList = _logs.value.filter { !it.isSynced }
        if (unsyncedList.isEmpty()) {
            onResult(true, "All logs are already up to date.")
            return
        }

        if (!isFirebaseLive) {
            // Mock syncing simulation
            val updatedList = _logs.value.map { it.copy(isSynced = true) }
            _logs.value = updatedList
            onResult(true, "Mock Sync Complete: Synced ${unsyncedList.size} items to Mock Database")
            return
        }

        try {
            val db = firestoreDb ?: return onResult(false, "Cloud database is unavailable.")
            var syncCount = 0
            var successCount = 0

            for (logItem in unsyncedList) {
                val data = mapOf(
                    "userId" to (currentUserUid ?: "anonymous"),
                    "email" to (currentUserEmail ?: "anonymous"),
                    "timestamp" to logItem.timestamp,
                    "type" to logItem.type,
                    "description" to logItem.description,
                    "createdTime" to System.currentTimeMillis()
                )
                
                db.collection("telemetry_logs").add(data)
                    .addOnCompleteListener { task ->
                        syncCount++
                        if (task.isSuccessful) {
                            successCount++
                            // Update log state as synced
                            val currentList = _logs.value.map {
                                if (it.id == logItem.id) it.copy(isSynced = true) else it
                            }
                            _logs.value = currentList
                        }
                        if (syncCount == unsyncedList.size) {
                            if (successCount == unsyncedList.size) {
                                onResult(true, "Cloud Sync Successful: uploaded all logs.")
                            } else {
                                onResult(false, "Cloud Sync Partial: uploaded $successCount of ${unsyncedList.size} logs.")
                            }
                        }
                    }
            }
        } catch (e: Exception) {
            onResult(false, "Firestore Sync Error: ${e.localizedMessage}")
        }
    }

    /**
     * Sends an email verification link to the current authenticated user.
     */
    fun sendEmailVerification(onResult: (Boolean, String) -> Unit) {
        if (!isFirebaseLive) {
            Log.d(TAG, "[MOCK] Sent email verification link.")
            onResult(true, "Verification email sent (Offline Mock Mode)")
            return
        }

        try {
            val user = firebaseAuth?.currentUser
            if (user != null) {
                user.sendEmailVerification()
                    .addOnCompleteListener { task ->
                        if (task.isSuccessful) {
                            onResult(true, "Verification email sent successfully.")
                        } else {
                            onResult(false, task.exception?.localizedMessage ?: "Failed to send verification email.")
                        }
                    }
            } else {
                onResult(false, "No authenticated user found.")
            }
        } catch (e: Exception) {
            onResult(false, "Firebase Verification Error: ${e.localizedMessage}")
        }
    }

    /**
     * Reloads the current user profile to fetch fresh status (e.g., email verification).
     */
    fun reloadUser(onResult: (Boolean, String) -> Unit) {
        if (!isFirebaseLive) {
            // Mock reload success - makes email verified
            isEmailVerified = true
            onResult(true, "Mock user reloaded. Email is verified.")
            return
        }

        try {
            val user = firebaseAuth?.currentUser
            if (user != null) {
                user.reload()
                    .addOnCompleteListener { task ->
                        if (task.isSuccessful) {
                            checkCurrentAuthState()
                            onResult(true, "User status updated.")
                        } else {
                            onResult(false, task.exception?.localizedMessage ?: "Failed to reload user profile.")
                        }
                    }
            } else {
                onResult(false, "No authenticated user found.")
            }
        } catch (e: Exception) {
            onResult(false, "Firebase Reload Error: ${e.localizedMessage}")
        }
    }

    /**
     * Saves user profile information (Name and Phone) into Firestore.
     */
    fun saveUserProfile(name: String, phone: String, onResult: (Boolean, String) -> Unit) {
        val uid = currentUserUid ?: return onResult(false, "User not authenticated.")
        val normalizedPhone = normalizePhoneNumber(phone)
        if (!isFirebaseLive) {
            Log.d(TAG, "[MOCK] Profile saved for $uid: Name=$name, Phone=$normalizedPhone")
            currentUserName = name
            currentUserPhone = normalizedPhone
            onResult(true, "Profile saved (Offline Mock Mode)")
            return
        }

        try {
            val db = firestoreDb ?: return onResult(false, "Cloud database is unavailable.")
            val profileData = mapOf(
                "name" to name,
                "phone" to normalizedPhone,
                "email" to (currentUserEmail ?: ""),
                "updatedAt" to System.currentTimeMillis()
            )
            
            db.collection("users").document(uid).set(profileData)
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        currentUserName = name
                        currentUserPhone = normalizedPhone
                        onResult(true, "Profile saved successfully.")
                    } else {
                        onResult(false, task.exception?.localizedMessage ?: "Failed to save profile.")
                    }
                }
        } catch (e: Exception) {
            onResult(false, "Firestore Error: ${e.localizedMessage}")
        }
    }

    /**
     * Links email/password credentials to the currently authenticated user (e.g. Google Sign-In user).
     * Handles the case where the credential is already linked (treats as success).
     */
    fun linkEmailPassword(password: String, onResult: (Boolean, String) -> Unit) {
        if (!isFirebaseLive) {
            Log.d(TAG, "[MOCK] Linked email/password with user account.")
            onResult(true, "Password set successfully (Offline Mock Mode).")
            return
        }

        val user = firebaseAuth?.currentUser ?: return onResult(false, "User not authenticated.")
        val email = user.email
            ?: currentUserEmail
            ?: return onResult(false, "No email associated with current user.")

        try {
            val credential = EmailAuthProvider.getCredential(email, password)
            user.linkWithCredential(credential)
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        Log.i(TAG, "Email/password credential linked successfully.")
                        onResult(true, "Password linked successfully.")
                    } else {
                        val errorCode = (task.exception as? com.google.firebase.auth.FirebaseAuthException)?.errorCode
                        if (errorCode == "ERROR_CREDENTIAL_ALREADY_IN_USE" ||
                            errorCode == "ERROR_EMAIL_ALREADY_IN_USE" ||
                            task.exception?.message?.contains("already") == true) {
                            // This credential is already linked — effectively a success
                            Log.w(TAG, "Credential already linked, treating as success.")
                            onResult(true, "Password already linked to this account.")
                        } else {
                            Log.e(TAG, "linkWithCredential failed: ${task.exception?.localizedMessage}")
                            onResult(false, task.exception?.localizedMessage ?: "Failed to link password.")
                        }
                    }
                }
        } catch (e: Exception) {
            onResult(false, "Failed to link password: ${e.localizedMessage}")
        }
    }

    /**
     * Signs in an existing user with a verified phone number.
     * Signs in anonymously in Firebase (to have a valid auth token) but overrides local
     * state properties with the fetched Firestore profile to link to the existing account.
     */
    fun loginWithVerifiedPhone(phone: String, onResult: (Boolean, String) -> Unit) {
        // Sign in FIRST, then read.
        //
        // This flow always signed in anonymously — just afterwards, so the profile lookup
        // ran with no auth token. That is the last thing forcing /users to be publicly
        // readable, and the fix is only an ordering change: get the token, then query.
        // Phone ownership has already been proven by the OTP before this is called.
        if (isFirebaseLive && firebaseAuth != null && firebaseAuth?.currentUser == null) {
            firebaseAuth?.signInAnonymously()
                ?.addOnCompleteListener { fetchPhoneProfileAndFinish(phone, onResult) }
                ?: fetchPhoneProfileAndFinish(phone, onResult)
        } else {
            fetchPhoneProfileAndFinish(phone, onResult)
        }
    }

    private fun fetchPhoneProfileAndFinish(phone: String, onResult: (Boolean, String) -> Unit) {
        fetchProfileByPhone(phone) { profileJson ->
            if (profileJson == null) {
                onResult(false, "Phone number is not registered. Please sign up first.")
                return@fetchProfileByPhone
            }
            
            val uidVal = profileJson.optString("uid")
            val nameVal = profileJson.optString("name")
            val emailVal = profileJson.optString("email")
            val phoneVal = profileJson.optString("phone")

            if (isFirebaseLive && firebaseAuth != null) {
                firebaseAuth?.signInAnonymously()?.addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        isLoggedIn = true
                        isGuestUser = false
                        currentUserPhone = phoneVal
                        currentUserUid = uidVal // Map to the registered Firestore UID
                        currentUserEmail = emailVal
                        currentUserName = nameVal
                        Log.d(TAG, "Logged in via Phone verification (Firebase Anonymous + mapped profile): $currentUserEmail")
                        onResult(true, "Authentication successful (via Phone OTP).")
                    } else {
                        // Offline fallback using the mapped profile
                        isLoggedIn = true
                        isGuestUser = false
                        currentUserPhone = phoneVal
                        currentUserUid = uidVal
                        currentUserEmail = emailVal
                        currentUserName = nameVal
                        Log.w(TAG, "Firebase Anonymous failed during phone login. Mapped profile offline.")
                        onResult(true, "Signed in via Phone verification (Offline Fallback).")
                    }
                }
            } else {
                isLoggedIn = true
                isGuestUser = false
                currentUserPhone = phoneVal
                currentUserUid = uidVal
                currentUserEmail = emailVal
                currentUserName = nameVal
                onResult(true, "Successfully signed in via Phone (Offline Mock Mode).")
            }
        }
    }
}
