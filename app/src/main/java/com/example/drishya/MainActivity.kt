package com.example.drishya

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.example.drishya.core.DrishyaState
import com.example.drishya.data.firebase.FirebaseManager
import com.example.drishya.speech.SpeakerManager
import com.example.drishya.theme.DrishyaTheme
import com.example.drishya.vision.VisionManager

class MainActivity : ComponentActivity() {

    // Voice capture + command handling live in NavigationForegroundService (so they
    // work screen-off); this activity only forwards triggers and handles permissions.
    //
    // Built lazily: creating a TextToSpeech binds to the engine's remote service, and this
    // instance only ever speaks permission-denial messages. Doing that work in onCreate put
    // it directly on the cold-start path, delaying the first frame for something most
    // launches never use.
    private val PREF_ASKED_BATTERY_EXEMPTION = "asked_battery_exemption"

    private val speakerManagerDelegate = lazy { SpeakerManager(this) }
    private val speakerManager by speakerManagerDelegate
    // VisionManager here powers the live camera preview + telemetry in MainScreen
    // (the Activity's UI has no access to the Service's headless pipeline).
    // NavigationEngine/StepDetector are NOT duplicated here — real navigation logic
    // runs once, in NavigationForegroundService.
    private lateinit var visionManager: VisionManager
    private lateinit var firebaseManager: FirebaseManager

    // Modern Activity Result API launcher for requesting location and camera permissions
    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineLocationGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] ?: false
        val coarseLocationGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] ?: false
        val cameraGranted = permissions[Manifest.permission.CAMERA] ?: false
        val activityRecognitionGranted = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            permissions[Manifest.permission.ACTIVITY_RECOGNITION] ?: false
        } else {
            true
        }

        if (fineLocationGranted || coarseLocationGranted) {
            Toast.makeText(this, "Location permission granted.", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Location permission is required for navigation.", Toast.LENGTH_LONG).show()
            speakerManager.speak("Location permission denied. GPS tracking is disabled.")
        }

        if (cameraGranted) {
            Toast.makeText(this, "Camera permission granted.", Toast.LENGTH_SHORT).show()
            startForegroundNavigationService()
        } else {
            Toast.makeText(this, "Camera permission is required for vision reading.", Toast.LENGTH_LONG).show()
            speakerManager.speak("Camera permission denied. Vision pipeline is disabled.")
        }
    }

    // Register modern Activity Result API launcher for RECORD_AUDIO permission request
    private val requestAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            Toast.makeText(this, "Audio permission granted.", Toast.LENGTH_SHORT).show()
            speakerManager.speak("Permission granted. Say, Hey Drishya, followed by your command.")
        } else {
            Toast.makeText(this, "Microphone permission is required for voice control.", Toast.LENGTH_LONG).show()
            speakerManager.speak("Microphone permission denied. Speech input is disabled.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialize managers for UI (Foreground service runs its own independent instances).
        // Location updates are owned entirely by the service — this activity used to build a
        // FusedLocationProviderClient it never called, purely as startup cost.
        firebaseManager = FirebaseManager(this)
        visionManager = VisionManager.get(this)

        // While this activity is visible it OWNS the camera (binding the preview unbinds
        // the service's analysis), so its detections must reach the service — which owns
        // speech — or nothing gets announced while the screen is on.
        visionManager.onFacesDetected = { sightings -> DrishyaState.onFacesSeen?.invoke(sightings) }
        visionManager.onObstacleDetected = { obstacle -> DrishyaState.onObstacleSeen?.invoke(obstacle) }
        visionManager.onTextDetected = { text -> DrishyaState.onTextSeen?.invoke(text) }

        // Background vision and navigation are handled by the Foreground Service.

        enableEdgeToEdge()
        setContent {
            DrishyaTheme {
                // Screen taps no longer trigger voice (removed by user request — accidental
                // touches kept opening the mic). Voice triggers: "Hey Drishya" wake word,
                // headset button, or volume-down long-press.
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainNavigation(
                        visionManager = visionManager,
                        firebaseManager = firebaseManager,
                        onSimulateLocation = { lat, lng ->
                            // Simulation in UI only updates state, service engine handles logic
                        },
                        onToggleSimulationMode = { active ->
                            firebaseManager.addLog(
                                type = "SYSTEM",
                                description = "Simulation mode changed to: $active"
                            )
                        },
                        onSpeak = { text -> speakerManager.speak(text) },
                        onMapInstalled = {
                            // The router builds its IndoorMap in the service's onCreate, so a
                            // freshly installed map only takes effect on a service restart.
                            restartNavigationService()
                            firebaseManager.addLog(
                                type = "SYSTEM",
                                description = "Indoor map replaced via AI floor-plan ingestion"
                            )
                        }
                    )
                }
            }
        }

        // Check and request location/camera/microphone permissions on launch
        checkAndRequestInitialPermissions()
    }

    private fun checkAndRequestInitialPermissions() {
        val needed = mutableListOf<String>()
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

        val hasActivityRecognition = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        if (hasFine || hasCoarse) {
            // Location permission already granted, service will handle it
        } else {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        if (hasCamera) {
            startForegroundNavigationService()
        } else {
            needed.add(Manifest.permission.CAMERA)
        }

        if (!hasActivityRecognition && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            needed.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }

        // Microphone up front: the service's always-on listening loop needs it from the
        // start, so we no longer wait for the user's first screen tap to ask.
        if (!hasAudio) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }

        if (needed.isNotEmpty()) {
            requestPermissionsLauncher.launch(needed.toTypedArray())
        }
    }

    // Location updates moved to NavigationForegroundService

    private fun startForegroundNavigationService() {
        val serviceIntent = android.content.Intent(this, com.example.drishya.core.NavigationForegroundService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
        requestBatteryExemptionIfNeeded()
    }

    /**
     * Asks to be exempt from battery optimisation, once.
     *
     * Not a nicety. The field OnePlus was logging
     * `OplusHansManager: freeze uid: … com.example.drishya … scene: LcdOn` — ColorOS had
     * frozen the process while the screen was on and the app was in the background. A frozen
     * process receives no camera frames, runs no speech recognition and makes no network
     * calls, so reading text, the wake word and outdoor navigation all stopped together with
     * no error logged anywhere. It looks exactly like the app being broken.
     *
     * A foreground service is not enough on ColorOS, MIUI or One UI; the exemption is. And
     * for an app meant to guide someone with the phone in their pocket, being frozen is not
     * a degraded state — it is total failure.
     *
     * Asked at most once: a dialog the user has already declined must not reappear on every
     * launch, least of all for someone navigating it with a screen reader.
     */
    private fun requestBatteryExemptionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return

        val power = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        if (power.isIgnoringBatteryOptimizations(packageName)) return

        val prefs = getSharedPreferences("drishya_setup", MODE_PRIVATE)
        if (prefs.getBoolean(PREF_ASKED_BATTERY_EXEMPTION, false)) return
        prefs.edit().putBoolean(PREF_ASKED_BATTERY_EXEMPTION, true).apply()

        try {
            startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")
                )
            )
            // Spoken as well as shown: the person this is for cannot read the dialog.
            speakerManager.speak(
                "Please allow Drishya to run in the background, so I keep working when the " +
                    "screen is off.",
                com.example.drishya.speech.SpeechClass.INSTRUCTION
            )
        } catch (e: Exception) {
            // Some builds hide this screen entirely; the app still works, just less reliably.
            android.util.Log.w("MainActivity", "Battery exemption screen unavailable: ${e.message}")
        }
    }

    /** Full stop/start cycle so the service rebuilds its router from the active map file. */
    private fun restartNavigationService() {
        val serviceIntent = android.content.Intent(this, com.example.drishya.core.NavigationForegroundService::class.java)
        stopService(serviceIntent)
        startForegroundNavigationService()
    }

    private fun checkAndStartVoiceFlow() {
        // Prevent voice capturing if the user is not authenticated yet
        if (!firebaseManager.isLoggedIn && !firebaseManager.isGuestUser) {
            return
        }

        when {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED -> {
                // Voice is owned by the foreground service (works screen-off); this
                // just forwards the trigger to it.
                val serviceCapture = DrishyaState.onVoiceCaptureRequested
                if (serviceCapture != null) {
                    Toast.makeText(this, "Listening for commands...", Toast.LENGTH_SHORT).show()
                    serviceCapture.invoke()
                } else {
                    Toast.makeText(this, "Navigation service is starting — try again.", Toast.LENGTH_SHORT).show()
                    startForegroundNavigationService()
                }
            }
            else -> {
                requestAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    // ── Volume-key push-to-talk ──
    // Long-pressing volume-down starts the voice flow without finding anything on the
    // screen — the first step toward fully pocket-operated input. A short press still
    // adjusts volume normally (forwarded manually because we consume the down event
    // to receive long-press tracking).

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            event.startTracking()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            checkAndStartVoiceFlow()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (!event.isCanceled) {
                // Short press: perform the volume change we swallowed in onKeyDown.
                val audioManager = getSystemService(AUDIO_SERVICE) as android.media.AudioManager
                audioManager.adjustStreamVolume(
                    android.media.AudioManager.STREAM_MUSIC,
                    android.media.AudioManager.ADJUST_LOWER,
                    android.media.AudioManager.FLAG_SHOW_UI
                )
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        // Self-heal: if the OS or a lifecycle race killed the navigation service while
        // the UI stayed alive, bring it back whenever the screen becomes visible.
        // Starting an already-running service is harmless (the service guards itself).
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startForegroundNavigationService()
        }
    }

    override fun onPause() {
        super.onPause()
        // The UI's camera binding dies with the activity's lifecycle; tell the service to
        // re-bind its own pipeline so background vision (hazards, faces, OCR) resumes
        // instead of staying dead for the rest of the session. Clearing ownership first is
        // what lets the service accept the camera; MainScreen re-claims it on resume.
        DrishyaState.uiOwnsCamera = false
        DrishyaState.onUiCameraReleased?.invoke()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Clean up UI managers (voice/mic teardown is owned by the service). Touching the
        // lazy speaker here would CREATE a TTS engine just to destroy it.
        if (speakerManagerDelegate.isInitialized()) speakerManager.destroy()
        DrishyaState.uiOwnsCamera = false

        // Stop background navigation only when the user is genuinely leaving. onDestroy
        // also fires on activity re-creation (relaunch intents, config changes), and the
        // old instance's onDestroy can run AFTER the new instance started the service —
        // unconditionally stopping here silently killed navigation while the UI lived on.
        if (isFinishing) {
            val serviceIntent = android.content.Intent(this, com.example.drishya.core.NavigationForegroundService::class.java)
            stopService(serviceIntent)
        }
    }
}
