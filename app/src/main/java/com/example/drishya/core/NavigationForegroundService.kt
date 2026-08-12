package com.example.drishya.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import com.example.drishya.R
import android.Manifest
import android.content.pm.PackageManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import com.example.drishya.announce.AnnouncerPolicy
import com.example.drishya.announce.WorldModel
import com.example.drishya.navigation.NavigationEngine
import com.example.drishya.navigation.LocationProvider
import com.example.drishya.navigation.PlaceSearchProvider
import com.example.drishya.speech.EarconPlayer
import com.example.drishya.speech.SpeakerManager
import com.example.drishya.speech.SpeechClass
import com.example.drishya.speech.VoiceIntentManager
import com.example.drishya.vision.VisionManager
import com.example.drishya.data.firebase.FirebaseManager

class NavigationForegroundService : LifecycleService() {

    private lateinit var speakerManager: SpeakerManager
    private lateinit var visionManager: VisionManager
    private lateinit var earconPlayer: EarconPlayer
    private lateinit var traceRecorder: TraceRecorder
    private lateinit var navigationEngine: NavigationEngine
    private lateinit var stepDetector: StepDetector
    private lateinit var firebaseManager: FirebaseManager
    private lateinit var locationProvider: LocationProvider
    private lateinit var voiceIntentManager: VoiceIntentManager
    private var mediaSession: MediaSession? = null

    // ── The announcer pipeline ──
    // Detectors WRITE facts into the world model; the policy is ticked once a second and
    // returns at most one thing worth saying. No detector speaks directly anymore.
    private lateinit var worldModel: WorldModel
    private lateinit var announcerPolicy: AnnouncerPolicy

    /** Cloud OCR for on-demand "read this" requests (see handleReadText). */
    private val cloudVisionOcr = com.example.drishya.vision.CloudVisionOcr()

    /** Resolves spoken real-world place names to coordinates (Places/Geocoding). */
    private val placeSearchProvider = PlaceSearchProvider()

    // ── Outdoor navigation ──
    // Absolute facing (compass + GPS course) and which world the user is in. Both are
    // meaningless indoors, so the compass only runs while outdoors — it is a sensor that
    // costs battery to answer a question nobody is asking in a corridor.
    private val outdoorHeading = com.example.drishya.navigation.OutdoorHeading()
    private lateinit var compassSensor: com.example.drishya.navigation.CompassSensor
    private val environmentDetector = com.example.drishya.navigation.EnvironmentDetector()

    /** Joins the indoor and outdoor legs of a single journey (see JourneyCoordinator). */
    private val journey = com.example.drishya.navigation.JourneyCoordinator()

    /** Builds an indoor map from a walked route (see MapRecorder). */
    private val mapRecorder = com.example.drishya.mapping.MapRecorder()

    /** Where a walked recording starts — the point a returning user actually begins at. */
    private val defaultAnchorName = "Entrance"

    /** Most recent on-device OCR text from EITHER pipeline, for the read-text fallback. */
    @Volatile
    private var lastSeenOcrText: String = ""

    /** How long "read this" waits for a camera frame before answering without one. */
    private val FRAME_WAIT_MS = 2500L

    /** Persisted in "drishya_audio": whether spoken obstacle alerts are switched on. */
    private val PREF_OBSTACLE_ALERTS = "obstacle_alerts_enabled"

    /** A spoken shortlist has no scrollbar; past three nobody remembers the first. */
    private val SPOKEN_RESULTS = 3
    private val NEARBY_RESULTS = 5

    /** How long "the second one" still refers to the list just read out. */
    private val OFFER_VALID_MS = 90_000L

    // onStartCommand runs on every startService() call (the Activity re-sends it on each
    // onResume as a self-heal); the sensor/camera/location pipelines must start only once.
    private var isSessionStarted = false

    override fun onCreate() {
        super.onCreate()
        Log.d("NavService", "NavigationForegroundService created")

        // Fresh tracking session: the engine/router below start from scratch (position at
        // the lobby, no goal), so the shared state must match. DrishyaState is a process-
        // wide singleton — without this, reopening the app kept the previous session's
        // goal, steps, instruction, and position while the router reset, and the two
        // disagreed about reality.
        DrishyaState.clear()

        firebaseManager = FirebaseManager(this)
        speakerManager = SpeakerManager(this)
        visionManager = VisionManager.get(this)
        earconPlayer = EarconPlayer(this)
        traceRecorder = TraceRecorder(this)
        navigationEngine = NavigationEngine(speakerManager, visionManager, this, earconPlayer)
        navigationEngine.traceRecorder = traceRecorder
        worldModel = WorldModel()
        announcerPolicy = AnnouncerPolicy(worldModel)
        compassSensor = com.example.drishya.navigation.CompassSensor(this, outdoorHeading)
        navigationEngine.outdoorHeading = outdoorHeading

        // Frame-scheduler hint: give OCR full cadence only while it can fix the position
        // (relocalizing / arrival confirmation); hazards get the camera otherwise.
        visionManager.ocrDemand = { navigationEngine.isOcrValuableNow() }

        stepDetector = StepDetector(this, navigationEngine.getIndoorRouter()).apply {
            onStepDetected = { heading ->
                DrishyaState.incrementStepCount()
                worldModel.noteStep() // walking-vs-standing signal for the announcer
                // While recording a map, strides are what MEASURE it — feed them first so
                // a mark landing on this step uses the up-to-date position.
                if (mapRecorder.isRecording) {
                    mapRecorder.onStep(stepDetector.strideLengthM, heading)
                    publishMappingGeometry() // live trail on screen as they walk
                }
                // Outdoors, GPS is the position source and dead reckoning is only noise —
                // feeding steps into the indoor router there would walk its estimate away
                // from a map the user isn't even inside. Steps still count for the world
                // model above (walking-vs-standing) and for map recording.
                if (DrishyaState.environment != DrishyaState.Environment.OUTDOOR) {
                    navigationEngine.processIndoorStep(heading)
                }
            }
            traceRecorder = this@NavigationForegroundService.traceRecorder
        }

        // Live heading feed for closed-loop guidance: lets the router confirm a pending
        // turn while the user pivots in place, before their next step lands.
        navigationEngine.getIndoorRouter().headingProvider = {
            stepDetector.currentRelativeHeading
        }

        // Re-anchor the heading baseline ONLY for the first goal of a session (user is
        // assumed to face map-forward when speaking it). Chained goals keep the baseline
        // so map bearings stay comparable — resetting it mid-session would rotate the
        // map frame to wherever the user happened to face and break turn confirmation.
        navigationEngine.onNewIndoorGoalStarted = { freshSession ->
            if (freshSession) stepDetector.resetHeading()
        }

        // OCR landmark fixes refine the stride-length estimate over time; feed it back in.
        navigationEngine.getIndoorRouter().onStrideCalibrated = { measuredStrideM ->
            stepDetector.updateStrideLength(measuredStrideM)
        }

        visionManager.onObstacleDetected = { obstacle -> worldModel.noteObstacle(obstacle) }

        visionManager.onFacesDetected = { sightings -> noteFaces(sightings) }

        visionManager.onTextDetected = { text ->
            if (text.isNotBlank()) lastSeenOcrText = text
            navigationEngine.processTextUpdate(text)
        }

        // Shared vision bus: when the UI is open IT owns the camera (CameraX unbinds ours),
        // so its detections arrive here instead. Same handlers either way — this service
        // is the only component that speaks.
        DrishyaState.onFacesSeen = { sightings -> noteFaces(sightings) }
        DrishyaState.onObstacleSeen = { obstacle -> worldModel.noteObstacle(obstacle) }
        DrishyaState.onTextSeen = { text ->
            if (text.isNotBlank()) lastSeenOcrText = text
            navigationEngine.processTextUpdate(text)
        }
        // On-screen recorder controls use the exact same path as the spoken commands.
        DrishyaState.onMappingCommand = { token -> handleVoiceCommand(token) }

        // The outdoor map screen picks destinations; the service owns the routing, exactly
        // as it owns every other decision that has to survive the screen going off.
        DrishyaState.onOutdoorDestinationChosen = { name, lat, lng ->
            startJourneyTo(name, lat, lng)
        }
        DrishyaState.onStopNavigation = {
            journey.cancel()
            DrishyaState.setNavigationGoal("NONE")
            DrishyaState.clearOutdoorRoute()
            speakerManager.speak("Navigation stopped.", SpeechClass.INSTRUCTION)
        }

        // Reaching an indoor goal while a street destination waits is the moment to tell
        // the user what happens next, so they know to keep walking out.
        navigationEngine.onIndoorArrival = { perform(journey.onIndoorArrival()) }

        DrishyaState.onUiCameraReleased = {
            // Re-bind our analysis pipeline now the UI has let go of the camera.
            visionManager.startCamera(this)
            Log.i("NavService", "UI released camera — service vision pipeline re-bound")
        }

        // Announce the route plan the instant a voice command sets a goal — without this,
        // the first spoken instruction had to wait for the user's next step or GPS tick.
        DrishyaState.onGoalActivated = {
            navigationEngine.onGoalActivated()
        }

        // Periodic progress heartbeat: while a route is active, re-announce the user's
        // situation after ~15 seconds of guidance silence (see processPeriodicUpdate).
        lifecycleScope.launch {
            while (isActive) {
                delay(5000L)
                navigationEngine.processPeriodicUpdate()
            }
        }

        // Announcer tick: once a second, ask the policy for the ONE thing worth saying
        // (usually nothing) and execute it. This loop is the only path from detections
        // to proactive speech.
        lifecycleScope.launch {
            while (isActive) {
                delay(1000L)
                // Recording a map is a focused, two-minute task done by someone who can
                // see — obstacle and face commentary during it is pure interference with
                // the mark confirmations, which are the only speech that matters here.
                if (mapRecorder.isRecording) continue
                val decision = announcerPolicy.tick(
                    navigating = DrishyaState.isNavigating,
                    simulationDemo = DrishyaState.isSimulationMode
                ) ?: continue
                executeAnnouncement(decision)
            }
        }

        locationProvider = LocationProvider(this)

        // ── Voice control lives in the SERVICE so it works with the screen off and the
        // phone pocketed. Triggers: screen tap / volume key (forwarded by the activity),
        // the LOST auto-recovery, and Bluetooth headset buttons via MediaSession. ──
        // ONE-TIME REPAIR: an earlier build muted STREAM_SYSTEM to suppress recognizer
        // beeps, not knowing OnePlus aliases it to STREAM_RING — which silently disabled
        // the user's incoming-call ringer, and that mute outlives the app. Undo it once;
        // the flag stops us from ever overriding a silent mode the user chose deliberately.
        run {
            val prefs = getSharedPreferences("drishya_audio", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("ring_mute_repaired", false)) {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                    am.adjustStreamVolume(android.media.AudioManager.STREAM_SYSTEM, android.media.AudioManager.ADJUST_UNMUTE, 0)
                    am.adjustStreamVolume(android.media.AudioManager.STREAM_RING, android.media.AudioManager.ADJUST_UNMUTE, 0)
                    Log.i("NavService", "Repaired ring/system stream mute left by earlier build")
                } catch (e: Exception) {
                    Log.w("NavService", "Ring unmute repair failed: ${e.message}")
                }
                prefs.edit().putBoolean("ring_mute_repaired", true).apply()
            }
            // Restore the user's object-alert choice. Muting has to survive a restart —
            // having to re-silence the app every session is its own kind of nagging.
            announcerPolicy.obstacleAlertsEnabled = prefs.getBoolean(PREF_OBSTACLE_ALERTS, true)
        }

        voiceIntentManager = VoiceIntentManager(this)
        // Destinations from the ACTIVE map (including AI-ingested rooms the hardcoded
        // vocabulary has never heard of, like "kitchen"): resolve spoken text against
        // the live map's names and aliases.
        voiceIntentManager.destinationResolver = { spokenText ->
            navigationEngine.getIndoorRouter().map.findMentioned(spokenText)?.id
        }
        // NOTE: the TTS mic-gate (which silences non-emergency speech while the mic is
        // open) is driven by the loop ONLY around COMMAND sessions — NOT by the recognizer
        // opening for every passive wake-word session. Otherwise, with the mic re-arming
        // continuously, the gate would swallow nearly all spoken guidance. During passive
        // listening the app speaks freely; the recognizer simply ignores anything that
        // isn't the wake word, so there's no risk of it hearing its own voice as a command.
        DrishyaState.onVoiceCaptureRequested = { startVoiceCapture() }
        // Audio-path handoff: the passive loop keeps the media stream muted (recognizer
        // beep suppression), so the moment ANY app sound starts — guidance TTS, hazard
        // earcon — cancel the open passive session (cancel is silent, no end tone) and
        // restore the stream. The loop's isTtsSpeaking wait then keeps the mic closed
        // until the speech finishes, and the next passive re-arm re-mutes.
        DrishyaState.onAppAudioStarting = {
            if (!DrishyaState.isVoiceCaptureActive) {
                // Never cancel a COMMAND capture for ordinary speech — the mic-gate in
                // SpeakerManager already drops non-emergency speech during those; an
                // EMERGENCY alert, though, must win even over an open command mic.
                voiceIntentManager.stopListening()
            }
            voiceIntentManager.unmuteRecognizerBeep()
        }
        setupMediaSession()

        // Always-on hands-free listening: no tap, no button. The loop keeps re-arming
        // the mic so the user can just say "take me to the washroom" whenever.
        startContinuousListening()

        createNotificationChannel()
    }

    // ── Always-on voice ────────────────────────────────────────────────────────────
    // A single coroutine owns the microphone for the service's whole life. It opens the
    // recognizer, suspends until a result lands, handles it, then loops. It idles (not
    // busy-waits) while paused, while the app is mid-sentence, or after repeated errors.

    private var listeningLoopJob: kotlinx.coroutines.Job? = null

    /**
     * When true, the next loop session is a COMMAND session: it beeps and accepts a command
     * WITHOUT requiring the wake word. Set by a physical trigger (tap / volume / headset) or
     * right after "Hey Drishya" is heard, so the follow-up command needn't repeat the name.
     */
    @Volatile
    private var commandModeRequested = false

    private fun startContinuousListening() {
        if (listeningLoopJob?.isActive == true) return
        listeningLoopJob = lifecycleScope.launch {
            // Give TTS/permissions a beat to settle before the first mic open.
            delay(1500L)
            var consecutiveErrors = 0
            while (isActive) {
                // Missing mic permission: can't listen at all. Idle and re-check —
                // the user may grant it from the app later without a restart.
                if (ContextCompat.checkSelfPermission(this@NavigationForegroundService, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    delay(3000L)
                    continue
                }
                // Paused by "stop listening": stay quiet until a manual trigger resumes.
                // Release the recognizer-tone mute while idle — no sessions are running,
                // so normal system sounds should come back.
                if (DrishyaState.isListeningPaused && !commandModeRequested) {
                    voiceIntentManager.unmuteRecognizerBeep()
                    delay(500L)
                    continue
                }
                // Don't open the mic while the app is still speaking, or it captures the
                // tail of its own voice. Wait it out (bounded, so a stuck flag can't hang).
                var waitedForTts = 0
                while (isActive && DrishyaState.isTtsSpeaking && waitedForTts < 6000) {
                    delay(150L)
                    waitedForTts += 150
                }

                // Two kinds of session:
                //  • COMMAND session (commandModeRequested): the user just said "Hey Drishya",
                //    or physically triggered (tap/headset). We beep and accept the command
                //    directly — no wake word needed, its own tone is wanted confirmation.
                //  • PASSIVE session (default): silently wait for the wake word. Its start
                //    tone is muted so there's no endless beeping, and anything not addressed
                //    to "Drishya" is ignored.
                val commandSession = commandModeRequested
                commandModeRequested = false
                if (commandSession) {
                    earconPlayer.listening()
                    // Only NOW gate app speech: the user is about to speak a command and we
                    // must not talk over them. Cleared in finally so guidance flows again.
                    DrishyaState.setVoiceCaptureActive(true)
                }

                val token = try {
                    captureOnce(
                        suppressBeep = !commandSession,
                        requireWakeWord = !commandSession
                    )
                } finally {
                    if (commandSession) DrishyaState.setVoiceCaptureActive(false)
                }
                val recovered = handleLoopToken(token, commandSession)
                consecutiveErrors = if (recovered) 0 else consecutiveErrors + 1

                // Back off after a run of hard failures (recognizer wedged, no network)
                // so we don't spin the mic — but never give up; recover on the next tick.
                if (consecutiveErrors >= 3) {
                    Log.w("NavService", "Voice loop backing off after $consecutiveErrors errors")
                    delay(4000L)
                    consecutiveErrors = 0
                } else {
                    // Brief gap keeps the recognizer from throwing ERROR_RECOGNIZER_BUSY on
                    // an immediate re-arm; kept short to shrink the deaf window between
                    // sessions so a command spoken right after one ends isn't lost.
                    delay(250L)
                }
            }
        }
    }

    /** Opens the recognizer once and suspends until it returns a single classified token. */
    private suspend fun captureOnce(suppressBeep: Boolean, requireWakeWord: Boolean): String =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            voiceIntentManager.startListening(suppressBeep, requireWakeWord) { token ->
                if (cont.isActive) cont.resume(token)
            }
            cont.invokeOnCancellation { voiceIntentManager.stopListening() }
        }

    /**
     * Handles one token from the continuous loop. Returns true when the session was
     * "healthy" (produced a real result, including a benign no-match), false on a hard
     * recognizer/network error that should count toward the back-off.
     *
     * [commandSession] is true only when the user had addressed us ("Hey Drishya") or
     * physically triggered — i.e. a command is genuinely expected. It decides whether an
     * unintelligible phrase is answered aloud, and it's the wake gate that keeps the phone
     * from acting on, or talking over, nearby conversation.
     */
    private fun handleLoopToken(token: String, commandSession: Boolean): Boolean {
        return when (token) {
            "SPEECH_ERROR" -> false
            // silence / re-arm / manual restart / not addressed to us: loop again, no chatter
            "NO_INPUT", "SUPERSEDED", "CANCELLED", "NO_WAKE_WORD" -> true
            "WAKE_WORD_ONLY" -> {
                // "Hey Drishya" with no clear command yet — acknowledge and open a command
                // session next so the user can say their destination without repeating the name.
                commandModeRequested = true
                speakerManager.speak("Yes?", SpeechClass.INSTRUCTION)
                true
            }
            "UNKNOWN" -> {
                // Command expected but not understood: short reprompt + auto-reopen the
                // mic so the user just says it again — no button, no long lecture. After
                // a failed retry, give the full guidance once instead of looping forever.
                if (commandSession) {
                    if (unknownRetryCount == 0) {
                        unknownRetryCount = 1
                        commandModeRequested = true
                        speakerManager.speak("Please repeat. I did not understand.", SpeechClass.INSTRUCTION)
                    } else {
                        unknownRetryCount = 0
                        speakerManager.speak(
                            "Sorry, I still did not understand. Say a destination like washroom, or say stop, repeat, or where am I.",
                            SpeechClass.INSTRUCTION
                        )
                    }
                }
                true
            }
            else -> {
                unknownRetryCount = 0
                handleVoiceCommand(token)
                true
            }
        }
    }

    /**
     * Face sightings feed the world model; the announcer decides if/when a name is
     * spoken. (Announcement rules that used to live here — per-name cooldowns, track
     * re-entry — moved into AnnouncerPolicy with the rest of the speech decisions.)
     */
    private fun noteFaces(sightings: List<com.example.drishya.vision.FaceSighting>) {
        worldModel.noteFaces(sightings)
        if (sightings.any { it.name != null }) {
            // Kept for the UI/state consumers; the announcer itself reads the world model.
            DrishyaState.markNamedFaceSeen()
        }
    }

    /** Executes one announcer decision: earcons, speech on the right lane, telemetry. */
    private fun executeAnnouncement(decision: AnnouncerPolicy.Decision) {
        if (decision.urgent) {
            earconPlayer.hazard() // instant signal; the spoken detail follows
            navigationEngine.noteEmergencyAnnounced()
        }
        if (decision.softEarcon) {
            earconPlayer.soft()
        }
        if (decision.text.isNotBlank()) {
            when {
                decision.urgent ->
                    speakerManager.speak(decision.text, SpeechClass.EMERGENCY)
                decision.deferrable ->
                    // Wait-for-quiet lane: never interrupts guidance, expires if stale.
                    speakerManager.speakWhenQuiet(decision.text, SpeechClass.CHATTER, decision.ttlMs)
                else ->
                    speakerManager.speak(decision.text, SpeechClass.INSTRUCTION)
            }
        }
        decision.log?.let { (type, description) ->
            firebaseManager.addLog(type = type, description = description)
        }
    }

    /** One free "please repeat" retry per command attempt (see UNKNOWN handling). */
    @Volatile
    private var unknownRetryCount = 0

    /**
     * Manual trigger (screen tap, volume long-press, headset button). With the always-on
     * loop running, its job is to (a) resume if the user had paused listening and (b) cut
     * short any current wait so the mic opens right now. It no longer opens the recognizer
     * itself — the loop owns the mic — which removes the old double-open race.
     */
    private fun startVoiceCapture() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            speakerManager.speak("Microphone permission is needed. Please open the Drishya app and allow the microphone.")
            return
        }
        if (DrishyaState.isListeningPaused) {
            DrishyaState.setListeningPaused(false)
            speakerManager.speak("Listening again.", SpeechClass.INSTRUCTION)
        }
        commandModeRequested = true
        // Cut the app off mid-sentence. Pressing the button means "listen to me now", and
        // the loop refuses to open the mic while TTS is playing (or it hears its own
        // voice) — so a press during a long announcement used to wait out the whole
        // sentence before even beeping. Stopping the speech makes the trigger feel
        // immediate, and the user was clearly not listening to it anyway.
        speakerManager.stopSpeaking()
        // If a session is mid-flight, restart it now so an early/second press retries
        // immediately instead of waiting out the current one.
        voiceIntentManager.stopListening()
        // Ensure the loop exists (e.g. if it had fully stopped); it self-guards duplicates.
        startContinuousListening()
    }

    /**
     * Executes a classified voice command. Runs against the service's own pipelines —
     * the live camera cache for READ_TEXT/WHAT_IS_IN_FRONT and the real router map for
     * destinations — so it works identically whether the screen is on, off, or locked.
     */
    private fun handleVoiceCommand(classifiedToken: String) {
        firebaseManager.addLog(type = "VOICE_COMMAND", description = "Speech classified token: $classifiedToken")

        // A real-world place the indoor map doesn't know ("take me to the pharmacy").
        // Handled before the token table because it carries a payload rather than being a
        // fixed token, and because it resolves asynchronously and speaks its own result.
        if (classifiedToken.startsWith(VoiceIntentManager.PLACE_QUERY_PREFIX)) {
            startOutdoorPlaceNavigation(
                classifiedToken.removePrefix(VoiceIntentManager.PLACE_QUERY_PREFIX)
            )
            return
        }

        // "the second one" — picking from a list this service just read out.
        if (classifiedToken.startsWith(VoiceIntentManager.PICK_RESULT_PREFIX)) {
            handleResultChoice(
                classifiedToken.removePrefix(VoiceIntentManager.PICK_RESULT_PREFIX).toIntOrNull()
            )
            return
        }

        // "next option" retargets the journey; it speaks its own confirmation.
        if (classifiedToken == "NEXT_OPTION") {
            handleNextOption()
            return
        }

        // "what's nearby" resolves asynchronously and speaks its own list.
        if (classifiedToken == "NEARBY") {
            speakNearbyPlaces()
            return
        }

        // "mark kitchen" while recording a map — also payload-carrying.
        if (classifiedToken.startsWith(VoiceIntentManager.MARK_PLACE_PREFIX)) {
            handleMarkPlace(classifiedToken.removePrefix(VoiceIntentManager.MARK_PLACE_PREFIX))
            return
        }

        // Saving a map restarts this service (the router loads its map in onCreate), and
        // the restart tears down the TTS engine. So this one speaks its own confirmation
        // and waits for it to FINISH before restarting — otherwise the user hears their
        // map being saved cut off mid-sentence and can't tell whether it worked.
        if (classifiedToken == "FINISH_MAPPING") {
            handleFinishMapping()
            return
        }

        // "Read this" goes to Cloud Vision, which needs a network round trip and so speaks
        // its own answer when it lands rather than blocking the command handler.
        if (classifiedToken == "READ_TEXT") {
            handleReadText()
            return
        }

        val response: String = when (classifiedToken) {
            "EXIT" -> {
                // Route to the exit the MAP knows about. This previously invented a
                // destination 33 m north-east of the user — and, with no GPS fix, 33 m
                // north-east of SAN FRANCISCO — then guided them toward it with complete
                // confidence. Walking a blind user to a fabricated point is the worst
                // failure this app can produce, because it never announces itself as one.
                val exitNode = resolveExitToken()
                if (exitNode != null) {
                    journey.requestIndoorDestination()
                    DrishyaState.setNavigationGoal(exitNode)
                    firebaseManager.addLog(type = "NAVIGATION", description = "Routing to exit node $exitNode")
                    "" // the engine announces the route itself
                } else {
                    "I don't know where the exit is on this map. Record one, or say the name of a place."
                }
            }
            "WHAT_IS_IN_FRONT" -> {
                val obstacle = visionManager.getLatestObstacle()
                if (obstacle != null) {
                    "%s detected, about %.1f meters ahead".format(obstacle.label, obstacle.relativeDistance)
                } else "No obstacles detected ahead"
            }
            "WHO_IS_THERE" -> visionManager.describePeopleAhead()
            "STOP" -> {
                if (DrishyaState.isNavigating) {
                    DrishyaState.setNavigationGoal("NONE")
                    "Navigation stopped."
                } else "Nothing to stop."
            }
            "WHERE_AM_I" -> {
                val instruction = DrishyaState.currentInstruction
                val goal = DrishyaState.activeGoal.lowercase().replace('_', ' ')
                when {
                    !DrishyaState.isNavigating -> "No navigation is active. Say a destination to start."
                    // On a street route, "how far" has a real answer — distance and time
                    // remaining came back with the route and were previously only shown
                    // on screen, which is no use to the person the app is for.
                    DrishyaState.routeRemainingM > 0f -> buildString {
                        append("Heading to $goal. ")
                        append(spokenDistance(DrishyaState.routeRemainingM))
                        if (DrishyaState.routeEtaSeconds > 0) {
                            append(", about ${(DrishyaState.routeEtaSeconds / 60f).roundToInt()} minutes")
                        }
                        append(" to go.")
                        if (instruction.isNotBlank()) append(" $instruction")
                    }
                    instruction.isNotBlank() -> "Heading to $goal. $instruction"
                    else -> "Heading to $goal."
                }
            }
            "REPEAT" -> {
                val instruction = DrishyaState.currentInstruction
                if (instruction.isNotBlank()) instruction else "Nothing to repeat yet."
            }
            "PAUSE_LISTENING" -> {
                DrishyaState.setListeningPaused(true)
                "Okay, I've stopped listening. Press your headset button, or long-press volume down, when you want me again."
            }
            "RESUME_LISTENING" -> {
                DrishyaState.setListeningPaused(false)
                commandModeRequested = true
                "Listening again. Say where you'd like to go."
            }
            "NEXT_TURN" -> {
                val maneuver = DrishyaState.nextManeuver
                when {
                    !DrishyaState.isNavigating -> "No route is running. Say a place to go to."
                    maneuver.isBlank() -> DrishyaState.currentInstruction
                        .ifBlank { "Keep going. I'll tell you at the next turn." }
                    DrishyaState.nextManeuverDistanceM > 0f ->
                        "In ${DrishyaState.nextManeuverDistanceM.roundToInt()} meters, $maneuver"
                    else -> maneuver
                }
            }
            "FACING" -> {
                val heading = DrishyaState.outdoorHeadingDeg
                if (heading != null) {
                    "You're facing ${com.example.drishya.navigation.OutdoorHeading.compassPoint(heading)}."
                } else {
                    // Indoors there is no true north to report, only a relative bearing —
                    // which is meaningless as an answer to "which way am I facing".
                    "I can't tell your compass direction right now. ${DrishyaState.currentDirection}."
                }
            }
            "MAP_RECENTER" -> {
                DrishyaState.requestMapAction(DrishyaState.MapAction.RECENTER)
                "Map centred on you."
            }
            "MAP_ZOOM_IN" -> {
                DrishyaState.requestMapAction(DrishyaState.MapAction.ZOOM_IN)
                "Zoomed in."
            }
            "MAP_ZOOM_OUT" -> {
                DrishyaState.requestMapAction(DrishyaState.MapAction.ZOOM_OUT)
                "Zoomed out."
            }
            "MODE_OUTDOOR" -> {
                environmentDetector.override(
                    com.example.drishya.navigation.EnvironmentDetector.Environment.OUTDOOR
                )
                applyEnvironment(
                    com.example.drishya.navigation.EnvironmentDetector.Environment.OUTDOOR,
                    announce = false
                )
                "Outdoor mode. Say a place and I'll walk you there."
            }
            "MODE_INDOOR" -> {
                environmentDetector.override(
                    com.example.drishya.navigation.EnvironmentDetector.Environment.INDOOR
                )
                applyEnvironment(
                    com.example.drishya.navigation.EnvironmentDetector.Environment.INDOOR,
                    announce = false
                )
                "Indoor mode."
            }
            "MODE_AUTO" -> {
                environmentDetector.clearOverride()
                DrishyaState.updateEnvironment(DrishyaState.environment, pinned = false)
                "I'll work out where you are automatically."
            }
            "MUTE_OBJECTS" -> setObstacleAlerts(false)
            "UNMUTE_OBJECTS" -> setObstacleAlerts(true)
            "START_MAPPING" -> startMapRecording()
            "CANCEL_MAPPING" -> {
                if (mapRecorder.isRecording) {
                    val places = mapRecorder.markCount
                    mapRecorder.cancel()
                    publishMappingStatus("Recording discarded — say undo to get it back.")
                    // Name what was thrown away and offer the way back in the same breath:
                    // this is the one mapping command that destroys work, and the speech
                    // recognizer that triggers it is the least reliable input we have.
                    "Recording discarded. $places places lost. Say undo if that was a mistake."
                } else "No recording is running."
            }
            "UNDO_CANCEL_MAPPING" -> {
                if (mapRecorder.isRecording) {
                    "Recording is still running. Nothing to undo."
                } else if (mapRecorder.undoCancel()) {
                    publishMappingStatus("Recording restored.")
                    "Restored. ${mapRecorder.markCount} places. Carry on."
                } else {
                    "There's no cancelled recording to restore."
                }
            }
            "MAPPING_STATUS" -> {
                if (mapRecorder.isRecording) {
                    val names = mapRecorder.markNames()
                    "Recording is on. ${names.size} places so far: ${names.joinToString(", ")}."
                } else {
                    "No recording is running. Say, start mapping, to begin one."
                }
            }
            "NO_INPUT" -> "I didn't hear anything. Try again after the beep."
            "SPEECH_ERROR" -> "Speech recognition failed. Please try again."
            else -> {
                // A room on the indoor map: this replaces any street destination that was
                // waiting, so stepping outside later must not resurrect it.
                journey.requestIndoorDestination()
                // Anything else: a destination on the ACTIVE map (fixed vocabulary or a
                // room the dynamic resolver recognized), or genuinely unknown speech.
                if (navigationEngine.getIndoorRouter().map.resolve(classifiedToken) != null) {
                    DrishyaState.setNavigationGoal(classifiedToken, 0.0, 0.0)
                    firebaseManager.addLog(
                        type = "NAVIGATION",
                        description = "Indoor target set: $classifiedToken (IndoorRouter mode)"
                    )
                    "" // the engine announces the route itself
                } else {
                    // Understood the word, but it's not a place on the ACTIVE map — say
                    // that specifically instead of a generic "didn't understand".
                    "${classifiedToken.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }} is not on this map."
                }
            }
        }

        if (response.isNotBlank()) {
            speakerManager.speak(response, SpeechClass.INSTRUCTION)
        }
    }

    // ── Map recording by walking ────────────────────────────────────────────────────
    // The user walks their building once, naming places as they reach them. Distances
    // between marks are measured strides, so the resulting map is metrically true —
    // unlike the AI floor-plan flow, whose coordinates are proportional guesses.

    /** Begins a recording at the user's current spot, which becomes the map's origin. */
    /**
     * Everything that a GPS fix feeds besides the route itself: which environment we are
     * in, the compass's magnetic correction, and the course-over-ground that outranks the
     * compass while walking.
     */
    private fun onLocationFix(location: android.location.Location) {
        val accuracy = if (location.hasAccuracy()) location.accuracy
        else com.example.drishya.navigation.EnvironmentDetector.NO_FIX_ACCURACY_M

        environmentDetector.noteFix(accuracy)?.let { applyEnvironment(it, announce = true) }

        if (DrishyaState.environment == DrishyaState.Environment.OUTDOOR) {
            compassSensor.updateDeclination(location.latitude, location.longitude, location.altitude.toFloat())
            if (location.hasBearing()) {
                outdoorHeading.noteGpsBearing(location.bearing, location.speed)
            }
            DrishyaState.updateOutdoorHeading(outdoorHeading.current()?.degrees)
        }
    }

    /**
     * Carries out whatever the journey coordinator decided. Kept in one place so the
     * indoor leg, the outdoor leg and the handoff between them all go through the same
     * code path — the alternative is three near-identical blocks that drift apart.
     */
    private fun perform(action: com.example.drishya.navigation.JourneyCoordinator.Action) {
        when (action) {
            is com.example.drishya.navigation.JourneyCoordinator.Action.RouteIndoor -> {
                speakerManager.speak(action.say, SpeechClass.INSTRUCTION)
                DrishyaState.setNavigationGoal(action.nodeToken)
            }
            is com.example.drishya.navigation.JourneyCoordinator.Action.StartOutdoor -> {
                speakerManager.speak(action.say, SpeechClass.INSTRUCTION)
                DrishyaState.setNavigationGoal(
                    action.destination.name,
                    action.destination.lat,
                    action.destination.lng
                )
            }
            is com.example.drishya.navigation.JourneyCoordinator.Action.Say ->
                speakerManager.speak(action.text, SpeechClass.INSTRUCTION)
            com.example.drishya.navigation.JourneyCoordinator.Action.None -> {}
        }
    }

    /**
     * The exit node on the ACTIVE indoor map, or null when there isn't one. Tries the
     * usual names for "the way out"; a recorded map's anchor is normally called Entrance,
     * which is the same door named from the other side.
     */
    private fun resolveExitToken(): String? {
        val map = navigationEngine.getIndoorRouter().map
        return com.example.drishya.navigation.JourneyCoordinator.EXIT_TOKENS
            .firstNotNullOfOrNull { token -> map.resolve(token)?.id }
    }

    /**
     * The list of places last read out, so "the second one" means something.
     *
     * Held only briefly: a stale list is a trap — the user says "number two" expecting the
     * pharmacies they just heard and gets the second result of a search from ten minutes
     * ago, which is a wrong destination delivered with full confidence.
     */
    private var offeredPlaces: List<com.example.drishya.navigation.PlaceSearchProvider.Place> =
        emptyList()
    private var offeredAtMs = 0L

    /** Distance phrased for the ear: kilometres past a point where metres stop meaning much. */
    private fun spokenDistance(metres: Float): String =
        if (metres >= 1000f) "%.1f kilometers".format(metres / 1000f)
        else "${metres.roundToInt()} meters"

    /** Reads out what is around the user, numbered so it can be chosen from by voice. */
    private fun speakNearbyPlaces() {
        if (!placeSearchProvider.isAvailable) {
            speakerManager.speak("Place search isn't set up.", SpeechClass.INSTRUCTION)
            return
        }
        if (DrishyaState.currentLatitude == 0.0 && DrishyaState.currentLongitude == 0.0) {
            speakerManager.speak(
                "I don't have your location yet. Step outside and try again.",
                SpeechClass.INSTRUCTION
            )
            return
        }
        speakerManager.speak("Looking around.", SpeechClass.INSTRUCTION)
        placeSearchProvider.searchPlaces(
            query = "places to visit",
            nearLat = DrishyaState.currentLatitude,
            nearLng = DrishyaState.currentLongitude,
            limit = NEARBY_RESULTS
        ) { places -> offerPlaces(places, "nearby") }
    }

    /**
     * Speaks a numbered shortlist and remembers it for selection. Capped at three: a list
     * read aloud has no scrollbar, and by the fifth item nobody remembers the first.
     */
    private fun offerPlaces(
        places: List<com.example.drishya.navigation.PlaceSearchProvider.Place>,
        what: String
    ) {
        if (places.isEmpty()) {
            speakerManager.speak("I couldn't find anything $what.", SpeechClass.INSTRUCTION)
            return
        }
        val shortlist = places.take(SPOKEN_RESULTS)
        offeredPlaces = shortlist
        offeredAtMs = System.currentTimeMillis()

        val spoken = shortlist.mapIndexed { index, place ->
            val away = place.distanceM?.let { ", ${it.roundToInt()} meters" } ?: ""
            "${index + 1}. ${place.name}$away"
        }.joinToString(". ")
        speakerManager.speak(
            "$spoken. Say the number to go there.",
            SpeechClass.INSTRUCTION
        )
    }

    /**
     * Moves to the next-nearest candidate for the place last asked for.
     *
     * This is what makes "go to the nearest one automatically" safe. Picking silently would
     * otherwise be irreversible without repeating the whole request, and the nearest
     * pharmacy is not always the one someone means.
     */
    private fun handleNextOption() {
        val fresh = System.currentTimeMillis() - offeredAtMs <= OFFER_VALID_MS
        val current = DrishyaState.destinationName
        val remaining = if (fresh) offeredPlaces.filter { !it.name.equals(current, true) } else emptyList()

        if (remaining.isEmpty()) {
            speakerManager.speak(
                "I don't have another option for that. Say the place again to search once more.",
                SpeechClass.INSTRUCTION
            )
            return
        }
        val next = remaining.first()
        // Drop it from the pool so repeating the command keeps moving down the list.
        offeredPlaces = offeredPlaces.filter { !it.name.equals(next.name, true) }
        val away = next.distanceM?.let { ", ${it.roundToInt()} meters away" } ?: ""
        speakerManager.speak("Going to ${next.name}$away instead.", SpeechClass.INSTRUCTION)
        startJourneyTo(next.name, next.lat, next.lng)
    }

    /** Acts on "the second one" against the list last read out. */
    private fun handleResultChoice(position: Int?) {
        val fresh = System.currentTimeMillis() - offeredAtMs <= OFFER_VALID_MS
        if (offeredPlaces.isEmpty() || !fresh) {
            speakerManager.speak(
                "I don't have a list open. Say, find, and a place name.",
                SpeechClass.INSTRUCTION
            )
            return
        }
        val place = position?.let { offeredPlaces.getOrNull(it - 1) }
        if (place == null) {
            speakerManager.speak(
                "That wasn't one of the ${offeredPlaces.size} options.",
                SpeechClass.INSTRUCTION
            )
            return
        }
        offeredPlaces = emptyList()
        startJourneyTo(place.name, place.lat, place.lng)
    }

    /**
     * Starts a journey to a real-world place, from wherever the user happens to be.
     *
     * Outside, that is street guidance straight away. Inside, it is a route to the exit
     * with the street leg held until they are actually out — which is the whole point:
     * the user asks once, and the app deals with the fact that getting there involves two
     * completely different navigation problems.
     */
    private fun startJourneyTo(name: String, lat: Double, lng: Double) {
        val action = journey.requestOutdoorDestination(
            com.example.drishya.navigation.JourneyCoordinator.Destination(name, lat, lng),
            when (DrishyaState.environment) {
                DrishyaState.Environment.OUTDOOR ->
                    com.example.drishya.navigation.EnvironmentDetector.Environment.OUTDOOR
                DrishyaState.Environment.INDOOR ->
                    com.example.drishya.navigation.EnvironmentDetector.Environment.INDOOR
                else -> com.example.drishya.navigation.EnvironmentDetector.Environment.UNKNOWN
            },
            exitToken = resolveExitToken()
        )
        firebaseManager.addLog("NAVIGATION", "Journey requested to $name (leg=${journey.leg})")
        perform(action)
    }

    /**
     * Applies an environment change: starts or stops the compass, and tells the user. The
     * announcement matters — a mode switch changes what the app can do for them, and a
     * silent switch reads as the app breaking.
     */
    private fun applyEnvironment(
        env: com.example.drishya.navigation.EnvironmentDetector.Environment,
        announce: Boolean
    ) {
        val mapped = when (env) {
            com.example.drishya.navigation.EnvironmentDetector.Environment.OUTDOOR ->
                DrishyaState.Environment.OUTDOOR
            com.example.drishya.navigation.EnvironmentDetector.Environment.INDOOR ->
                DrishyaState.Environment.INDOOR
            else -> DrishyaState.Environment.UNKNOWN
        }
        DrishyaState.updateEnvironment(mapped, environmentDetector.isManuallyOverridden)

        if (mapped == DrishyaState.Environment.OUTDOOR) {
            compassSensor.start()
        } else {
            compassSensor.stop()
            outdoorHeading.reset()
            DrishyaState.updateOutdoorHeading(null)
        }

        // The handoff itself: stepping outside is what starts a waiting street route.
        val handoff = journey.onEnvironmentChanged(env)
        val handedOff = handoff !is com.example.drishya.navigation.JourneyCoordinator.Action.None

        if (announce) {
            firebaseManager.addLog("SYSTEM", "Environment switched to $mapped")
        }
        // The routine "you're outside, outdoor navigation is ready" is GONE. It told the
        // user nothing they could act on, and near a window or a doorway GPS accuracy
        // wanders across the thresholds, so it repeated — which is how a status line
        // becomes nagging. The switch still happens silently; the only time the change is
        // worth saying out loud is when it actually starts something, and the handoff line
        // below says that itself ("You're outside. Now heading to City Pharmacy.").
        //
        // The mode is still available on demand: the WALK tab shows it, and "which way am
        // I facing" answers from it.
        perform(handoff)
    }

    /**
     * The ongoing notification. While a map recording is running it reports the live count
     * and the last place marked — the one indicator visible with the screen off and the
     * app closed, so the user can confirm at a glance that the walk is being recorded.
     */
    private fun buildNotification(): android.app.Notification {
        val recording = mapRecorder.isRecording
        val title = if (recording) "Drishya · Recording map" else "Drishya Active"
        val text = if (recording) {
            val names = mapRecorder.markNames()
            "${names.size} places marked" + if (names.isNotEmpty()) " · ${names.last()}" else ""
        } else {
            "Hands-free navigation is running in the background."
        }
        return NotificationCompat.Builder(this, "DRISHYA_NAV_CHANNEL")
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .build()
    }

    /**
     * Live geometry for the on-screen map. Called once per stride, so it deliberately does
     * NOT rebuild the notification — that is a system IPC and has no business running at
     * walking cadence.
     */
    private fun publishMappingGeometry() {
        DrishyaState.updateMappingGeometry(
            path = mapRecorder.pathPoints().map { DrishyaState.MapPoint(it[0], it[1]) },
            marks = mapRecorder.marks().map {
                DrishyaState.MapPoint(it.x, it.y, it.displayName)
            },
            position = DrishyaState.MapPoint(mapRecorder.x, mapRecorder.y),
            totalDistanceM = mapRecorder.totalDistanceM,
            sinceMarkM = mapRecorder.distanceSinceMarkM
        )
    }

    /** Pushes recorder state to the notification and the UI in one place. */
    private fun publishMappingStatus(message: String) {
        DrishyaState.updateMappingStatus(
            active = mapRecorder.isRecording,
            places = mapRecorder.markNames(),
            message = message
        )
        // Mapping commands skip the wake word while a recording runs — that is what makes
        // "mark kitchen" land in one recognizer session instead of two.
        voiceIntentManager.mappingMode = mapRecorder.isRecording
        if (mapRecorder.isRecording) publishMappingGeometry()
        try {
            NotificationManagerCompat.from(this).notify(1, buildNotification())
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS not granted — the spoken confirmation still lands.
            Log.w("NavService", "Could not update notification: ${e.message}")
        }
    }

    /**
     * Reads whatever the camera is pointed at, using Cloud Vision for accuracy.
     *
     * Falls back to the on-device result whenever the cloud read is unavailable or comes
     * back empty — offline, no key, bad signal. The user still gets an answer; it is just
     * the one the phone could manage alone, which is what they had before.
     */
    private fun handleReadText() {
        val capture = DrishyaState.requestOcrFrame
        if (capture == null) {
            speakerManager.speak(
                "The camera isn't running. Open the app and try again.",
                SpeechClass.INSTRUCTION
            )
            return
        }

        speakerManager.speak("Reading.", SpeechClass.INSTRUCTION)

        // Ask the camera OWNER for a fresh frame. Scavenging whatever a background lane
        // last cached was the bug: the OCR lane only runs at full rate while navigation
        // wants a sign, and the service's own pipeline is unbound whenever the app is on
        // screen — so "read this" answered "no text detected" almost every time.
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)

        capture { frame ->
            if (!delivered.compareAndSet(false, true)) return@capture
            lifecycleScope.launch { readFrame(frame) }
        }

        // A frame only arrives if the camera is actually producing them; if it isn't, the
        // user must hear something rather than silence.
        lifecycleScope.launch {
            delay(FRAME_WAIT_MS)
            if (delivered.compareAndSet(false, true)) {
                Log.w("NavService", "No camera frame within ${FRAME_WAIT_MS}ms for read text")
                readFrame(null)
            }
        }
    }

    /** Runs cloud OCR on [frame], falling back to the most recent on-device reading. */
    private suspend fun readFrame(frame: android.graphics.Bitmap?) {
        val cloudText = if (frame != null && cloudVisionOcr.isAvailable) {
            withContext(Dispatchers.IO) {
                try {
                    cloudVisionOcr.read(frame)
                } finally {
                    if (!frame.isRecycled) frame.recycle()
                }
            }
        } else {
            if (frame != null && !frame.isRecycled) frame.recycle()
            null
        }

        // The on-device lane's text arrives over the shared vision bus, so it is available
        // whichever pipeline owns the camera.
        val text = cloudText ?: lastSeenOcrText
        firebaseManager.addLog(
            type = "TEXT_READING",
            description = "Read via ${if (cloudText != null) "Cloud Vision" else "on-device"}: ${text.take(120)}"
        )
        speakerManager.speak(readTextReply(text), SpeechClass.INSTRUCTION)
    }

    /**
     * Shapes raw OCR into a sentence a speech engine can actually read, then wraps it.
     * OCR returns a page LAYOUT, not prose — see SpokenText for what that costs if it is
     * spoken unchanged.
     */
    private fun readTextReply(raw: String): String {
        val spoken = com.example.drishya.vision.SpokenText.forSpeech(raw)
        return if (spoken.isNotBlank()) "Text reads: $spoken"
        else "No text detected. Point the camera at the text and try again."
    }

    /**
     * Turns spoken obstacle alerts on or off and remembers the choice. Route guidance,
     * face announcements and every voice command keep working either way — this is the
     * object lane only, which is the part users ask to be rid of.
     */
    private fun setObstacleAlerts(enabled: Boolean): String {
        announcerPolicy.obstacleAlertsEnabled = enabled
        getSharedPreferences("drishya_audio", Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_OBSTACLE_ALERTS, enabled).apply()
        firebaseManager.addLog("SYSTEM", "Obstacle alerts ${if (enabled) "enabled" else "muted"}")
        return if (enabled) {
            "Object alerts are back on."
        } else {
            "Object alerts off. I'll still guide you and tell you who's around. " +
                "Say, start object alerts, to turn them back on."
        }
    }

    private fun startMapRecording(): String {
        if (mapRecorder.isRecording) {
            return "Already recording. Walk to a place and say, mark, then its name."
        }
        // Any active route would fight the recorder for the step stream.
        if (DrishyaState.isNavigating) DrishyaState.setNavigationGoal("NONE")

        // The heading baseline must be the user's facing RIGHT NOW: every recorded
        // coordinate is relative to it, and so is the map that comes out.
        stepDetector.resetHeading()
        val result = mapRecorder.start(defaultAnchorName)
        return if (result is com.example.drishya.mapping.MapRecorder.MarkResult.Added) {
            firebaseManager.addLog(type = "MAPPING", description = "Map recording started")
            // Kept short on purpose: during a recording every extra word delays the next
            // mark, and the full instructions are on screen in the Map tab.
            val message = "Recording. Walk and name each place."
            publishMappingStatus(message)
            message
        } else {
            publishMappingStatus("Couldn't start recording.")
            "I couldn't start recording. Please try again."
        }
    }

    /** Records the user's current position under a spoken name. */
    private fun handleMarkPlace(rawName: String) {
        if (!mapRecorder.isRecording) {
            speakerManager.speak("Not recording. Say, start mapping.", SpeechClass.INSTRUCTION)
            return
        }
        val response = when (val result = mapRecorder.mark(rawName)) {
            is com.example.drishya.mapping.MapRecorder.MarkResult.Added -> {
                val metres = result.distanceFromPreviousM.roundToInt()
                firebaseManager.addLog(
                    type = "MAPPING",
                    description = "Marked ${result.mark.displayName} at (%.1f, %.1f)".format(
                        result.mark.x, result.mark.y
                    )
                )
                // Reading the measured distance back is the user's only way to catch a
                // bad stride estimate while they can still redo the walk.
                if (metres > 0) {
                    "${result.mark.displayName}. $metres meters. ${mapRecorder.markCount} places."
                } else {
                    "${result.mark.displayName}. ${mapRecorder.markCount} places."
                }
            }
            is com.example.drishya.mapping.MapRecorder.MarkResult.Revisited ->
                "Back at ${result.mark.displayName}. Loop closed."
            is com.example.drishya.mapping.MapRecorder.MarkResult.Rejected -> result.reason
        }
        // A distinct chime per mark: confirmation that lands before the sentence does, and
        // survives being missed in a noisy corridor.
        earconPlayer.soft()
        publishMappingStatus(response)
        speakerManager.speak(response, SpeechClass.INSTRUCTION)
    }

    /**
     * Speaks the outcome of saving a map, and only restarts the service once the user has
     * actually heard it. [finishMapRecording] reports whether a restart is owed.
     */
    private fun handleFinishMapping() {
        val (message, savedNewMap) = finishMapRecording()
        publishMappingStatus(message)
        if (savedNewMap) {
            speakerManager.speak(message, SpeechClass.INSTRUCTION) { restartSelfForNewMap() }
        } else {
            speakerManager.speak(message, SpeechClass.INSTRUCTION)
        }
    }

    /**
     * Closes the recording, saves it to the library, and makes it the active map.
     * Returns the spoken response and whether a service restart is needed to load it.
     */
    private fun finishMapRecording(): Pair<String, Boolean> {
        if (!mapRecorder.isRecording) return "No recording is running." to false
        return try {
            val json = mapRecorder.finish()
            val names = mapRecorder.markNames()
            val mapName = "Walked · ${names.size} places · " +
                java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US)
                    .format(java.util.Date())
            val saved = com.example.drishya.mapping.MapStore.saveToLibrary(this, json, mapName)
            if (com.example.drishya.mapping.MapStore.activateFromLibrary(this, saved.id)) {
                firebaseManager.addLog(
                    type = "MAPPING",
                    description = "Recorded map saved and activated: $mapName"
                )
                // The router builds its map in onCreate, so the new map only takes effect
                // after a restart — same constraint the AI ingestion flow has. The caller
                // performs it once this sentence has finished playing.
                "Saved. ${names.size} places. Now your active map." to true
            } else {
                "I built the map but couldn't activate it. It's saved in your map library." to false
            }
        } catch (e: IllegalStateException) {
            // Not enough places yet — recoverable, so keep recording.
            (e.message ?: "There isn't enough recorded yet to save a map.") to false
        } catch (e: Exception) {
            mapRecorder.cancel()
            "The recording couldn't be saved: ${e.message}" to false
        }
    }

    /** Restarts this service so IndoorRouter reloads the newly activated map. */
    private fun restartSelfForNewMap() {
        val intent = Intent(this, NavigationForegroundService::class.java)
        stopSelf()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    /**
     * Resolves a spoken real-world destination to coordinates and starts outdoor
     * navigation. Speaks its own progress because the lookup is a network round trip —
     * silence between the command and the route would read as "it ignored me".
     */
    private fun startOutdoorPlaceNavigation(query: String) {
        if (!placeSearchProvider.isAvailable) {
            speakerManager.speak(
                "Outdoor place search isn't set up. I can only navigate places on the indoor map.",
                SpeechClass.INSTRUCTION
            )
            return
        }
        if (DrishyaState.currentLatitude == 0.0 && DrishyaState.currentLongitude == 0.0) {
            speakerManager.speak(
                "I don't have your location yet. Step outside or wait a moment, then try again.",
                SpeechClass.INSTRUCTION
            )
            return
        }

        speakerManager.speak("Looking for $query.", SpeechClass.INSTRUCTION)
        placeSearchProvider.searchPlaces(
            query = query,
            nearLat = DrishyaState.currentLatitude,
            nearLng = DrishyaState.currentLongitude,
            limit = SPOKEN_RESULTS
        ) { places ->
            if (places.isEmpty()) {
                speakerManager.speak(
                    "I couldn't find $query nearby. Try saying the name differently.",
                    SpeechClass.INSTRUCTION
                )
                firebaseManager.addLog(type = "NAVIGATION", description = "Place lookup failed: $query")
                return@searchPlaces
            }

            // ── Nearest wins, immediately ──
            // Asked to GO somewhere, the user has already decided; reading out three
            // candidates makes them hold a list in their head and answer a question they
            // did not ask. Field report: it was confusing. So the nearest match is taken
            // and the walk starts.
            //
            // The alternatives are kept rather than discarded, and the confirmation names
            // the way out — so a wrong first guess costs one sentence instead of a wasted
            // journey. That keeps the reason the list existed without the cost of it.
            val nearest = places.first()
            offeredPlaces = places
            offeredAtMs = System.currentTimeMillis()

            val away = nearest.distanceM?.let { ", ${it.roundToInt()} meters away" } ?: ""
            val alternatives = if (places.size > 1) {
                " Say, next option, for a different one."
            } else ""
            speakerManager.speak("Going to ${nearest.name}$away.$alternatives", SpeechClass.INSTRUCTION)

            startJourneyTo(nearest.name, nearest.lat, nearest.lng)
        }
    }

    /**
     * Bluetooth headset / wired-headset button → voice capture, even with the screen
     * locked and the phone pocketed. Known limit: while another media app is actively
     * playing, that app may hold button priority.
     */
    private fun setupMediaSession() {
        mediaSession = MediaSession(this, "DrishyaVoiceButton").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (event?.action == KeyEvent.ACTION_DOWN) {
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_HEADSETHOOK,
                            KeyEvent.KEYCODE_MEDIA_PLAY,
                            KeyEvent.KEYCODE_MEDIA_PAUSE,
                            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                                Log.i("NavService", "Headset button → voice capture")
                                startVoiceCapture()
                                return true
                            }
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent)
                }
            })
            // An active session with a PLAYING state is what routes button events here.
            setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                    .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                    .build()
            )
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        
        startForeground(1, buildNotification())

        if (!isSessionStarted) {
            isSessionStarted = true

            // Start Step Detector
            stepDetector.start()

            // Start Vision Pipeline — but never on top of a live viewfinder. The activity
            // starts us on every resume, and binding here would unbind its preview and
            // leave the HUD black. The UI forwards its detections to us anyway (see the
            // shared vision bus), so waiting costs nothing; onUiCameraReleased hands the
            // camera back the moment the screen goes away.
            if (!DrishyaState.uiOwnsCamera) {
                visionManager.startCamera(this)
            }

            // Start Location Updates
            locationProvider.startLocationUpdates { location ->
                if (!DrishyaState.isSimulationMode) {
                    DrishyaState.updateLocation(
                        latitude = location.latitude,
                        longitude = location.longitude,
                        accuracy = location.accuracy,
                        speed = location.speed
                    )
                    onLocationFix(location)
                    navigationEngine.processLocationUpdate(location.latitude, location.longitude)
                }
            }
        }

        return Service.START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d("NavService", "NavigationForegroundService destroyed")
        DrishyaState.onGoalActivated = null
        DrishyaState.onVoiceCaptureRequested = null
        DrishyaState.onAppAudioStarting = null
        DrishyaState.onFacesSeen = null
        DrishyaState.onObstacleSeen = null
        DrishyaState.onTextSeen = null
        DrishyaState.onUiCameraReleased = null
        DrishyaState.onMappingCommand = null
        DrishyaState.onOutdoorDestinationChosen = null
        DrishyaState.onStopNavigation = null
        DrishyaState.setVoiceCaptureActive(false)
        listeningLoopJob?.cancel()
        listeningLoopJob = null
        mediaSession?.release()
        voiceIntentManager.destroy()
        stepDetector.stop()
        compassSensor.stop()
        // NOT destroyed: the pipeline is process-scoped and shared with the UI, and this
        // service restarts itself whenever a map is saved. Tearing down the interpreters
        // and the analysis executor here would leave the restarted service — and any open
        // screen — with a dead camera lane. CameraX unbinds on its own when this
        // LifecycleService ends.
        speakerManager.destroy()
        earconPlayer.release()
        traceRecorder.close()
        locationProvider.stopLocationUpdates()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "DRISHYA_NAV_CHANNEL",
                "Drishya Navigation Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }
}
