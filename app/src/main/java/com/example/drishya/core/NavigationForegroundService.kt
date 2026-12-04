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
import com.example.drishya.voice.ConversationContext
import com.example.drishya.voice.ConversationState
import com.example.drishya.voice.IntentClassifier
import com.example.drishya.voice.SpeechPriority
import com.example.drishya.voice.VoiceLog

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

    /**
     * On-device "Hey Jarvis" detector. When available, idle listening is this — silent,
     * offline, continuous — instead of re-arming the system recogniser every few seconds.
     */
    private lateinit var wakeWordListener: com.example.drishya.wakeword.WakeWordListener

    /** The current command session was opened by the wake-word engine (not a button). */
    @Volatile
    private var wakeTriggered = false

    /** When the wake engine last fired, so the instant earcon isn't clipped by the mute. */
    @Volatile
    private var wakeHeardAtMs = 0L
    private var mediaSession: MediaSession? = null

    // ── The announcer pipeline ──
    // Detectors WRITE facts into the world model; the policy is ticked once a second and
    // returns at most one thing worth saying. No detector speaks directly anymore.
    private lateinit var worldModel: WorldModel
    private lateinit var announcerPolicy: AnnouncerPolicy

    /** Google Cloud Vision reads "read this" first while online (see readFrame). */
    private val cloudVisionOcr = com.example.drishya.vision.CloudVisionOcr()
    /** On-device OCR: the offline fallback for "read this" — no network call. */
    private val onDeviceOcr = com.example.drishya.vision.OnDeviceOcr()
    private val sceneDescriber = com.example.drishya.vision.SceneDescriber()
    private val assistantClient = com.example.drishya.assistant.AssistantClient()
    /** The last few questions and answers, so a follow-up makes sense. */
    private val assistantMemory = com.example.drishya.assistant.AssistantReply.Memory()
    @Volatile
    private var assistantInFlight = false

    /** A scene description is being fetched; a second ask is answered, not doubled. */
    @Volatile
    private var sceneInFlight = false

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

    /**
     * Hard ceiling on one microphone session. Sits above VoiceIntentManager's own 12-second
     * watchdog, so it only fires when that watchdog itself could not help — the case that
     * used to leave hands-free listening suspended forever with no error anywhere.
     */
    private val CAPTURE_TIMEOUT_MS = 15_000L

    /** How long to wait for an on-demand CameraX bind to produce a capture hook. */
    private val CAMERA_BIND_WAIT_MS = 2000L

    /** Persisted in "drishya_audio": whether spoken obstacle alerts are switched on. */
    private val PREF_OBSTACLE_ALERTS = "obstacle_alerts_enabled"
    private val PREF_AMBIENT_NAMING = "ambient_naming_enabled"

    /** A spoken shortlist has no scrollbar; past three nobody remembers the first. */
    private val SPOKEN_RESULTS = 3
    private val NEARBY_RESULTS = 5

    /** How long "the second one" still refers to the list just read out. */
    private val OFFER_VALID_MS = 90_000L

    // ── The conversation ────────────────────────────────────────────────────────────
    //
    // One state machine for the whole voice pipeline. Before this the only conversational
    // memory was a boolean saying whether the next mic session should skip the wake word, so
    // every utterance was read against the same flat keyword table no matter what had just
    // been said — which is why "navigate" was answered with "I did not understand" and why a
    // bare place name spoken after a question went nowhere.

    private val conversation = ConversationContext()

    /**
     * When a street leg started waiting for the user to be declared outdoors, or 0.
     * Drives the stalled-handoff rescue in [onLocationFix].
     */
    @Volatile
    private var awaitingHandoffSinceMs = 0L

    /**
     * True when we have a location good enough to route from. Deliberately generous: the
     * question is "can we start guiding" and not "is this a survey-grade fix".
     */
    private fun hasUsableFix(): Boolean =
        DrishyaState.currentLatitude != 0.0 || DrishyaState.currentLongitude != 0.0

    /** True between starting a "read this" and its answer arriving. */
    @Volatile
    private var readTextInFlight = false

    /**
     * Below this mean word confidence the OCR is guessing, and the reply says so rather than
     * sounding certain. (Set for Cloud Vision's scale; ML Kit's is also 0–1, but this has
     * not been re-checked against real on-device reads.)
     */
    private val LOW_OCR_CONFIDENCE = 0.6f

    /** How long a read may take before the user is told it is still working. */
    private val SLOW_READ_NOTICE_MS = 2_500L

    /** The detector runs every ~0.6 s; past this the camera isn't producing frames. */
    private val OBJECTS_WAIT_MS = 2_500L

    /** Length of the "listening" earcon, plus a margin, before muting its stream. */
    private val WAKE_EARCON_MS = 170L

    /** Most answers land in ~2 s; web-searched ones in ~8 s. Reassure only past this. */
    private val SLOW_ASSISTANT_NOTICE_MS = 2_500L

    /** A scene description takes 2–6 s; only reassure if it's on the slow end. */
    private val SLOW_SCENE_NOTICE_MS = 5_000L

    /**
     * The longest the microphone will be held shut waiting for the app to stop talking.
     * A bound, not a target — a stuck speaking flag must never leave the app permanently
     * deaf, which for a user with no screen is indistinguishable from it being dead.
     */
    private val TTS_WAIT_CAP_MS = 6_000

    /**
     * How long OBJECT/AMBIENT commentary may keep the microphone closed before it is cut.
     *
     * Raised from 900 ms after that truncated real announcements mid-word. An aggregated
     * line like "Several objects ahead. Chair one meter ahead." runs past two seconds, so
     * the old window guaranteed it was chopped. This is sized to let the sentences this
     * tier actually produces FINISH, and only bite on something unusually long — the deaf
     * window is still well under the 6 s a full-length utterance could hold before.
     */
    private val COMMENTARY_WAIT_CAP_MS = 2_500

    /**
     * The single path for everything the app says in reply to the user.
     *
     * Every spoken response goes through here so it lands in the queue with a priority and
     * gets recorded as the last thing said — which is what makes "repeat" able to give back
     * the exact sentence rather than regenerating a different answer.
     */
    private fun answer(
        text: String,
        priority: SpeechPriority = SpeechPriority.DIRECT_ANSWER,
        onDone: (() -> Unit)? = null
    ) {
        if (text.isBlank()) return
        conversation.rememberSpoken(text)
        speakerManager.speak(text, priority, onDone = onDone)
    }

    /** Moves the conversation, keeping the recogniser and the logs in step with it. */
    private fun goTo(state: ConversationState) {
        if (conversation.state == state) return
        VoiceLog.record(VoiceLog.Stage.STATE, "${conversation.state} -> $state")
        conversation.transition(state)
        voiceIntentManager.conversationState = state
        VoiceLog.currentState = state
    }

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
                DrishyaState.incrementStepCount(stepDetector.strideLengthM)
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
            tearDownNavigation()
            answer("Navigation stopped.")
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
                // ── Hands-free listening must never stay dead ──
                //
                // Belt and braces behind the loop's own exception guard: if the listening
                // coroutine has ended for ANY reason — an escaped throw, a cancelled scope,
                // a platform kill — bring it back. Silence with no way to recover is the one
                // failure a user who cannot see the screen cannot diagnose or work around.
                if (listeningLoopJob?.isActive != true) {
                    VoiceLog.record(VoiceLog.Stage.FAILURE, "listening loop was dead; restarting")
                    Log.w("NavService", "Listening loop had stopped — restarting it")
                    startContinuousListening()
                }
                try {
                    navigationEngine.processPeriodicUpdate()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e("NavService", "Periodic update failed: ${e.message}", e)
                }
            }
        }

        // Announcer tick: ask the policy for the ONE thing worth saying (usually nothing)
        // and execute it. This loop is the only path from detections to proactive speech,
        // which makes its own delay a hazard's LAST leg of latency on top of everything
        // the vision pipeline already spent finding it — a fresh, urgent, in-path
        // detection could sit in the world model for up to a second before this loop
        // even looked at it. Reported in the field as obstacle alerts "announcing very
        // late". tick() itself does no camera work or inference, only filters already-
        // computed state, so polling it far more often costs nothing meaningful; every
        // anti-chatter rule inside it (the emergency/ambient speech floors) is driven by
        // wall-clock timestamps, not by how often this loop asks — so a shorter delay can
        // only make it notice sooner that a floor has cleared, never speak more often
        // than those floors already allow.
        lifecycleScope.launch {
            while (isActive) {
                delay(200L)
                // Recording a map is a focused, two-minute task done by someone who can
                // see — obstacle and face commentary during it is pure interference with
                // the mark confirmations, which are the only speech that matters here.
                if (mapRecorder.isRecording) continue
                // Same reasoning as the listening loop: one bad tick must not end every
                // future announcement for the rest of the session.
                try {
                    val decision = announcerPolicy.tick(
                        navigating = DrishyaState.isNavigating,
                        simulationDemo = DrishyaState.isSimulationMode
                    ) ?: continue
                    executeAnnouncement(decision)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e("NavService", "Announcer tick failed: ${e.message}", e)
                }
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
            announcerPolicy.ambientNamingEnabled = prefs.getBoolean(PREF_AMBIENT_NAMING, false)
        }

        voiceIntentManager = VoiceIntentManager(this)
        wakeWordListener = com.example.drishya.wakeword.WakeWordListener(this).also {
            // Keeps running while the app talks (a restart costs ~1.3 s of warm-up), but its
            // detections are ignored then — some prompts say "Hey Jarvis" themselves.
            it.suppressed = { DrishyaState.isTtsSpeaking }
        }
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
                // Two kinds of session:
                //  • COMMAND session (commandModeRequested): the user just said "Hey Drishya",
                //    or physically triggered (tap/headset). We beep and accept the command
                //    directly — no wake word needed, its own tone is wanted confirmation.
                //  • PASSIVE session (default): silently wait for the wake word. Its start
                //    tone is muted so there's no endless beeping, and anything not addressed
                //    to "Drishya" is ignored.
                val commandSession = commandModeRequested
                commandModeRequested = false
                if (!commandSession) wakeTriggered = false

                // ── Why the mic waits for the app to finish talking ──
                //
                // It would be better if the user could just interrupt by speaking, and an
                // attempt at that was tried and removed, because on this hardware it cannot
                // work:
                //
                //  • Beep suppression MUTES the stream guidance plays on. A session opening
                //    mid-sentence either silences the announcement or, if it declines to
                //    mute, restores the constant beeping that was reported from the field.
                //  • The service cancels the open passive session the moment speech starts
                //    (to hand the audio path back), so a session left running is torn down
                //    within milliseconds anyway.
                //  • A command session accepts BARE commands, so it would hear "Navigation
                //    stopped" and act on the word "stopped". During a recording it would
                //    hear "say undo if that was a mistake" and undo the recording.
                //
                // So barge-in is the headset button, the volume long-press and the screen
                // tap — all of which cut the speech off instantly (see startVoiceCapture).
                // The cap below is a safety valve, not a target: a stuck speaking flag must
                // never leave the app permanently deaf.
                // ── Commentary does not get to keep the ear ──
                //
                // Every spoken word is a window in which "Hey Drishya" goes unheard, so
                // what the app is SAYING decides how long that window may be. Route
                // guidance, a direct answer or a hazard is worth missing a wake word for;
                // "chair two metres ahead" is not — and it was holding the mic shut for
                // its whole sentence exactly like a turn instruction.
                //
                // Low-priority speech therefore gets a short grace to finish, and is then
                // cut so the ear reopens. stopSpeaking() is the mechanism already written
                // for this ("barge-in used right before the microphone opens") — it drops
                // the commentary queued behind it but leaves SAFETY messages intact, so
                // nothing that matters is lost to make room.
                var waitedForTts = 0
                while (isActive && DrishyaState.isTtsSpeaking && waitedForTts < TTS_WAIT_CAP_MS) {
                    // ── A NAME is never cut, and nothing is cut early ──
                    //
                    // The first version of this cut everything at or below OBJECT after
                    // 900 ms. PERSON sits BELOW object in rank, so it was caught too — and
                    // "Rahul is coming toward you" takes about 1.8 s, so what the user
                    // actually heard was "Rahul is com—". A half-spoken name is worse than
                    // no name: it is the one announcement where the whole value is in the
                    // word being complete, and the user cannot ask the screen who it was.
                    //
                    // So faces are excluded outright, and the window for what remains is
                    // long enough for the sentences this tier really produces. Cutting is
                    // now the exception for an unusually long piece of commentary, not the
                    // normal path.
                    val speaking = speakerManager.speakingPriority
                    val isCommentary = speaking == SpeechPriority.OBJECT ||
                        speaking == SpeechPriority.AMBIENT
                    if (isCommentary && waitedForTts >= COMMENTARY_WAIT_CAP_MS) {
                        VoiceLog.record(
                            VoiceLog.Stage.INTERRUPT,
                            "cut $speaking speech to reopen the mic"
                        )
                        speakerManager.stopSpeaking()
                        break
                    }
                    delay(150L)
                    waitedForTts += 150
                }
                // ── Idle: wait for "Hey Jarvis" on the wake-word engine ──
                // No recogniser runs while waiting, so nothing beeps, nothing needs the
                // network, and nothing has to guess at the name. Map recording keeps the
                // recogniser loop, because its commands are spoken WITHOUT the wake word.
                if (!commandSession && wakeWordListener.isAvailable && !voiceIntentManager.mappingMode) {
                    voiceIntentManager.unmuteRecognizerBeep() // no passive sessions left to hide
                    if (awaitWakeWord()) {
                        wakeTriggered = true
                        commandModeRequested = true
                        goTo(ConversationState.LISTENING)
                    }
                    continue
                }

                if (commandSession) {
                    // One "speak now" cue, not two: after the wake engine the recogniser's own
                    // start tone is that cue; a button press still gets the earcon.
                    if (!wakeTriggered) earconPlayer.listening()
                    // Only NOW gate app speech: the user is about to speak a command and we
                    // must not talk over them. Cleared in finally so guidance flows again.
                    DrishyaState.setVoiceCaptureActive(true)
                }

                // ── Nothing in here may be allowed to end the loop ──
                //
                // handleLoopToken reaches into command handling, which touches Firebase,
                // place search, the map recorder, vision and TTS. A single exception
                // anywhere in that surface used to propagate out of `while (isActive)`,
                // complete the coroutine, and leave the app PERMANENTLY DEAF — no wake
                // word, no recovery, until the user found a physical button. For an app
                // whose whole promise is "just say Hey Drishya", that is total failure,
                // and it is exactly the "randomly stops responding" that was reported.
                val recovered = try {
                    val token = try {
                        if (wakeTriggered) {
                            // Let the instant earcon finish before the beep-mute lands on its stream.
                            val sinceWake = android.os.SystemClock.elapsedRealtime() - wakeHeardAtMs
                            if (sinceWake < WAKE_EARCON_MS) delay(WAKE_EARCON_MS - sinceWake)
                        }
                        captureOnce(
                            // After the wake engine, the earcon already said "speak now": mute
                            // the recogniser's own start tone so there's one beep, not two.
                            suppressBeep = !commandSession || wakeTriggered,
                            requireWakeWord = !commandSession
                        )
                    } finally {
                        if (commandSession) DrishyaState.setVoiceCaptureActive(false)
                    }
                    handleLoopToken(token, commandSession)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled // a real shutdown; let it through
                } catch (e: Throwable) {
                    Log.e("NavService", "Voice loop iteration failed: ${e.message}", e)
                    VoiceLog.record(VoiceLog.Stage.FAILURE, "loop iteration threw: ${e.message}")
                    false
                }
                consecutiveErrors = if (recovered) 0 else consecutiveErrors + 1

                // Back off after a run of hard failures (recognizer wedged, no network)
                // so we don't spin the mic — but never give up; recover on the next tick.
                //
                // ── Why this pause is short now ──
                //
                // It used to be four seconds, and those were four seconds with the mic
                // SHUT: a "Hey Drishya" spoken into that window was not misheard, it was
                // never heard at all, and the app answered nothing. Three failed sessions
                // take only a moment, so the window opened easily and closed the ear
                // exactly when a user, having got no answer, naturally tries again.
                //
                // The pause exists to stop a hot loop against a wedged recogniser, and
                // rebuilding the recogniser is what actually fixes that — so do that and
                // get back to listening rather than sitting deaf and hoping.
                if (consecutiveErrors >= 3) {
                    Log.w("NavService", "Voice loop backing off after $consecutiveErrors errors")
                    voiceIntentManager.resetRecognizer()
                    delay(1200L)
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

    /**
     * Runs the wake-word engine until it hears "Hey Jarvis" (true), or until something else
     * needs the microphone — a button press, "stop listening", a lost permission (false).
     * Always releases the mic before returning, so the recogniser can open next.
     */
    private suspend fun awaitWakeWord(): Boolean {
        val heard = java.util.concurrent.atomic.AtomicBoolean(false)
        wakeWordListener.start {
            // Answer the INSTANT the phrase is heard — beep + buzz now, not ~0.8 s later when
            // the recogniser has the mic ready (its own start tone is muted for this session).
            earconPlayer.listening()
            wakeHeardAtMs = android.os.SystemClock.elapsedRealtime()
            heard.set(true)
        }
        try {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                if (heard.get()) return true
                if (commandModeRequested || DrishyaState.isListeningPaused || voiceIntentManager.mappingMode) {
                    return false
                }
                delay(30L)
            }
            return false
        } finally {
            wakeWordListener.stop()
        }
    }

    /**
     * Opens the recognizer once and suspends until it returns a single classified token.
     *
     * Bounded by a timeout as a last resort. VoiceIntentManager has its own 12-second
     * watchdog, but that only helps if its callback still exists — and a session whose
     * callback was consumed by another path would leave this suspended FOREVER, which
     * silently ends hands-free listening with no error and no way back. The loop must
     * always get an answer, even a useless one.
     */
    private suspend fun captureOnce(suppressBeep: Boolean, requireWakeWord: Boolean): String {
        val result = kotlinx.coroutines.withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
            kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                voiceIntentManager.startListening(suppressBeep, requireWakeWord) { token ->
                    if (cont.isActive) cont.resume(token)
                }
                cont.invokeOnCancellation { voiceIntentManager.stopListening() }
            }
        }
        if (result == null) {
            VoiceLog.record(VoiceLog.Stage.FAILURE, "capture timed out; recovering the mic")
            voiceIntentManager.stopListening()
        }
        return result ?: "SPEECH_ERROR"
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
            "SPEECH_ERROR" -> {
                // Never expose the technical failure — "SpeechRecognizer exception" tells
                // the user nothing they can act on. And only say anything at all if they
                // were expecting an answer, or a failed passive re-arm would talk at them
                // out of nowhere every few seconds.
                if (commandSession) retryQuietlyOnce()
                false
            }

            // Re-arm / manual restart / not addressed to us: loop again, no chatter.
            "SUPERSEDED", "CANCELLED", "NO_WAKE_WORD" -> true

            "NO_INPUT" -> {
                handleSilence(commandSession)
                true
            }

            "WAKE_WORD_ONLY" -> {
                // "Hey Drishya" with no clear command yet — acknowledge and open a command
                // session next so the user says their destination without repeating the name.
                commandModeRequested = true
                goTo(ConversationState.LISTENING)
                answer("Yes?")
                true
            }

            "UNKNOWN" -> {
                // Command expected but not understood: short reprompt and auto-reopen the
                // mic so the user just says it again. After one failed retry, give the full
                // guidance once instead of looping forever.
                if (commandSession) {
                    if (unknownRetryCount == 0) {
                        unknownRetryCount = 1
                        commandModeRequested = true
                        goTo(ConversationState.LISTENING)
                        answer("Sorry, say that again.")
                    } else {
                        // Second miss in a row: stop and hand back to the wake word, without
                        // the spoken menu of examples (the user found it too much talk).
                        unknownRetryCount = 0
                        goTo(ConversationState.IDLE)
                    }
                }
                true
            }

            else -> {
                unknownRetryCount = 0
                quietRetryUsed = false
                conversation.clearUnanswered()
                goTo(ConversationState.PROCESSING_COMMAND)
                handleVoiceCommand(token)
                true
            }
        }
    }

    /**
     * Nothing was heard. Silence is only worth remarking on when a question is outstanding —
     * otherwise this fires on every passive re-arm, which is most of the time.
     *
     * Ask, reprompt once, then hand back to the wake word. Holding the microphone open past
     * that is not patience, it is an invitation to misread the next thing the user says to
     * somebody else as a destination.
     */
    private fun handleSilence(commandSession: Boolean = false) {
        if (!conversation.isAwaitingAnswer()) {
            // The user said "Hey Jarvis" and then we heard nothing usable.
            if (commandSession) retryQuietlyOnce()
            return
        }

        conversation.noteUnanswered()
        if (conversation.shouldGiveUpAsking()) {
            goTo(ConversationState.IDLE)
            answer("I still didn't hear a destination. Say, Hey Jarvis, when you're ready.")
        } else {
            commandModeRequested = true
            answer("I didn't hear a destination. You can say the name of a place.")
        }
    }

    /** True once a quiet retry has been spent; reset by any command that gets through. */
    private var quietRetryUsed = false

    /**
     * After "Hey Jarvis", nothing usable came back from the recogniser (silence, "no match",
     * or a recogniser error). Reopen the microphone once, with only its beep — no spoken
     * "I couldn't hear that", which the user found to be noise — so they just say the
     * command again. The beep is the cue, so this is not a silent failure. A second miss in a
     * row hands back to the wake word, quietly, rather than holding the mic open on whatever
     * is said nearby.
     */
    private fun retryQuietlyOnce() {
        if (!quietRetryUsed) {
            quietRetryUsed = true
            commandModeRequested = true
            goTo(ConversationState.LISTENING)
            VoiceLog.record(VoiceLog.Stage.ACTION, "nothing usable heard; reopening mic once (beep only)")
        } else {
            quietRetryUsed = false
            goTo(ConversationState.IDLE)
            VoiceLog.record(VoiceLog.Stage.ACTION, "nothing usable heard twice; back to wake word")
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
                // A hazard is the one thing entitled to cut off a turn instruction.
                decision.urgent ->
                    speakerManager.speakHighPriority(decision.text)

                // People: worth mentioning, never worth interrupting for, and stale within
                // seconds because the person has walked on.
                decision.deferrable ->
                    speakerManager.queueSpeech(
                        decision.text,
                        SpeechPriority.PERSON,
                        decision.ttlMs,
                        dedupeKey = decision.text
                    )

                // Ordinary object commentary. This used to be sent at the same rank as a
                // direct answer to the user, so unrequested chatter about a chair could cut
                // off the reply to a question they had actually asked. It now sits below
                // both navigation and the user's own commands, and dedupes against itself.
                else ->
                    speakerManager.speak(
                        decision.text,
                        SpeechPriority.OBJECT,
                        dedupeKey = decision.text
                    )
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
            answer("Microphone permission is needed. Please open the Drishya app and allow the microphone.")
            return
        }
        if (DrishyaState.isListeningPaused) {
            DrishyaState.setListeningPaused(false)
            answer("Listening again.")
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
    private fun dispatchVoiceCommand(classifiedToken: String) {
        firebaseManager.addLog(type = "VOICE_COMMAND", description = "Speech classified token: $classifiedToken")

        // ── Global control, before anything else ──
        // "Stop" has to work from every state and outrank whatever is being said, including
        // a half-finished turn instruction. Cancelling the queue as well as the sentence in
        // flight is the point: a user who has just cancelled must not then be read the three
        // announcements that were waiting behind it.
        if (classifiedToken == "STOP") {
            speakerManager.cancelSpeech()
            VoiceLog.record(VoiceLog.Stage.INTERRUPT, "user said stop")
            val wasNavigating = DrishyaState.isNavigating
            // Full teardown, not just the goal. Clearing the goal alone left the JOURNEY
            // armed: a street destination asked for from indoors sits in INDOOR_TO_EXIT
            // holding its pending destination, so the next time the user stepped outside —
            // for any reason at all — the environment handoff announced "You're outside.
            // Now heading to <place>" and started guiding them to somewhere they had
            // explicitly cancelled. It also left the route drawn on the map screen.
            tearDownNavigation()
            conversation.rememberDestination(null)
            goTo(ConversationState.IDLE)
            answer(if (wasNavigating) "Navigation stopped." else "Okay.")
            return
        }

        // "Repeat" replays the last thing SAID, verbatim, rather than regenerating an answer
        // that may well differ from the one the user missed.
        if (classifiedToken == "REPEAT") {
            if (!speakerManager.repeatLastSpeech()) {
                answer("I haven't said anything yet.")
            }
            return
        }

        // Asked to navigate without saying where. Answering "I did not understand" to this
        // was the most confusing thing the old pipeline did, because the user HAD been
        // understood — they just hadn't finished.
        if (classifiedToken == IntentClassifier.NAVIGATE_NO_TARGET) {
            askForDestination()
            return
        }

        // "Where am I" needs a network round trip, so it answers for itself.
        if (classifiedToken == "WHERE_AM_I") {
            handleWhereAmI()
            return
        }

        // ── Never start a journey in the middle of recording one ──
        //
        // A route started mid-recording walks the user away from the building they are
        // surveying and leaves the map half-built, and the recording is ten minutes of
        // someone's effort. So a room name spoken during a recording is refused, never
        // obeyed.
        //
        // ── Refused with a pip, not a sentence ──
        //
        // This fires on any room word picked up during the walk, wake-word or not — mostly
        // ordinary conversation. Spelling out how to mark and how to finish every time
        // meant the app lectured the user through their own survey with instructions it
        // had already given them when the recording started. The pip says "heard you,
        // did nothing" in 60ms, the same trade already made for obstacle blips.
        if (mapRecorder.isRecording && IntentClassifier.isDestination(classifiedToken)) {
            VoiceLog.record(VoiceLog.Stage.ACTION, "refused navigation during recording: $classifiedToken")
            earconPlayer.soft()
            return
        }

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

        // "Read this" waits for a fresh camera frame and a Cloud Vision (or on-device) read, so
        // it speaks its own answer when that lands rather than blocking the command handler.
        if (classifiedToken == "READ_TEXT") {
            handleReadText()
            return
        }

        // "What SCENE is in front of me" / "describe the scene" / "what do you see": a full AI
        // description of the camera view (OpenAI, via describeScene). Like reading, it answers
        // when the network does; the object detector is the fallback when it can't.
        if (classifiedToken == "DESCRIBE_SCENE") {
            handleDescribeScene()
            return
        }

        // "What OBJECT is in front of me" / "what's in front of me" / "any objects": the
        // on-device YOLO model names what it sees — instant, offline, no API call. The
        // product owner's split: objects on the phone, scenes from the AI.
        if (classifiedToken == "WHAT_IS_IN_FRONT") {
            handleWhatObjects()
            return
        }

        // A general question for the AI assistant — news, facts, explanations, anything.
        if (classifiedToken.startsWith(com.example.drishya.voice.IntentClassifier.ASK_PREFIX)) {
            handleAssistantQuestion(
                classifiedToken.removePrefix(com.example.drishya.voice.IntentClassifier.ASK_PREFIX)
            )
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
            "WHO_IS_THERE" -> visionManager.describePeopleAhead()
            "HOW_FAR" -> {
                val instruction = DrishyaState.currentInstruction
                val goal = DrishyaState.activeGoal.lowercase().replace('_', ' ')
                when {
                    !DrishyaState.isNavigating -> "No navigation is active. Say a destination to start."
                    // On a street route, "how far" has a real answer — distance and time
                    // remaining came back with the route and were previously only shown
                    // on screen, which is no use to the person the app is for.
                    DrishyaState.routeRemainingM > 0f -> streetProgressReport(goal)
                    instruction.isNotBlank() -> "Heading to $goal. $instruction"
                    else -> "Heading to $goal."
                }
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
                        "In ${com.example.drishya.navigation.GuidancePhraser.distance(
                            DrishyaState.nextManeuverDistanceM.toDouble()
                        )}, $maneuver."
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
            // Heard a recording word ("mapping", "recording") in a phrase we could not
            // resolve. It still has to say something — silence here reads as the app
            // ignoring a command — but not the full menu: the user is mid-walk and already
            // knows the two commands, so repeating them is noise, not help.
            "MAPPING_COMMAND_UNCLEAR" ->
                if (mapRecorder.isRecording) "Didn't catch that." else "Not recording."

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
            answer(response)
        }

    }

    /**
     * Settle back into a resting state so the next thing heard is read in the right light.
     *
     * Anything that opened its own conversation (a destination question, a list of options)
     * has already set its own state and is left alone — that is what the guard is for.
     *
     * ── Why this runs in a `finally` ──
     *
     * It used to sit at the BOTTOM of the dispatch body, which a dozen early returns never
     * reached. Device logs showed the conversation parked in PROCESSING_COMMAND across
     * session after session, and PROCESSING_COMMAND does not accept follow-ups — so after
     * any command that returned early, an answer spoken without the wake word was ignored.
     */
    private fun settleAfterCommand() {
        if (conversation.state == ConversationState.PROCESSING_COMMAND) {
            goTo(
                when {
                    mapRecorder.isRecording -> ConversationState.MAPPING
                    DrishyaState.isListeningPaused -> ConversationState.SLEEPING
                    DrishyaState.isNavigating -> ConversationState.NAVIGATING
                    else -> ConversationState.IDLE
                }
            )
        }
    }

    /** Runs one command and guarantees the conversation state settles afterwards. */
    private fun handleVoiceCommand(classifiedToken: String) {
        try {
            dispatchVoiceCommand(classifiedToken)
        } finally {
            settleAfterCommand()
        }
    }

    /**
     * Asks where the user wants to go and opens the ear for the answer.
     *
     * The state is what makes the answer land: in [ConversationState.WAITING_FOR_DESTINATION]
     * a bare "Apollo Pharmacy" is read as a destination rather than falling through the
     * keyword table as unrecognised speech, and no wake word is needed because the user is
     * answering a question that was just put to them.
     */
    /**
     * Answers "where am I" with the place the user is actually standing.
     *
     * This used to say "No navigation is active" — which is not an answer to the question,
     * and is worst precisely when the question matters. Someone asks where they are because
     * they are lost, and the phone knew the answer to within a few metres the whole time.
     *
     * While a route is running the answer carries BOTH halves: where you are, and what that
     * means for the journey. "You're on Nabha Road. 400 metres to go to Apollo Pharmacy" is
     * the sentence that actually orients somebody mid-walk — the address alone leaves them
     * wondering if they are still on track, and the distance alone tells them nothing about
     * where they are standing.
     */
    private fun handleWhereAmI() {
        val progress = routeProgressPhrase()

        if (!hasUsableFix()) {
            // Indoors there may be no fix at all, but the indoor router still knows the
            // position along the route — which is more useful than an apology.
            answer(
                if (progress != null) "I don't have a satellite fix. $progress"
                else "I don't know where you are yet. I'm still waiting for a location."
            )
            return
        }

        if (!placeSearchProvider.isAvailable) {
            answer(progress ?: "I can't look up addresses right now.")
            return
        }

        placeSearchProvider.describeLocation(
            DrishyaState.currentLatitude,
            DrishyaState.currentLongitude
        ) { address ->
            VoiceLog.record(
                VoiceLog.Stage.API,
                "reverse geocode -> ${address ?: "no address"} (sats=${DrishyaState.satellitesInFix})"
            )
            // ONE complete sentence, assembled before a word of it is spoken.
            val reply = buildString {
                if (address != null) append("You're near $address.") else append("I couldn't work out the address.")

                // ── Say when we are guessing ──
                //
                // With no satellite lock the position comes from WiFi and cell towers, which
                // resolves to wherever the access point was registered — it can sit a street
                // away while still reporting a small accuracy figure. Someone who cannot see
                // the map has no way to notice that, and acting on a confidently-stated wrong
                // location is how a person ends up crossing the wrong road.
                if (!DrishyaState.hasSatelliteFix) {
                    append(" I don't have a satellite lock, so this could be off by a fair way. ")
                    append("Step outside for a clearer fix.")
                }
                if (progress != null) append(" $progress")
            }
            answer(reply)
        }
    }

    /**
     * What the current route means from here, or null when nothing is running.
     * Shared by "where am I" and "how far" so the two can never disagree.
     */
    private fun routeProgressPhrase(): String? {
        if (!DrishyaState.isNavigating) return null
        val goal = conversation.activeDestination
            ?: DrishyaState.activeGoal.lowercase().replace('_', ' ')

        if (DrishyaState.routeRemainingM > 0f) return streetProgressReport(goal)
        val instruction = DrishyaState.currentInstruction
        return if (instruction.isNotBlank()) "On the way to $goal. $instruction." else "On the way to $goal."
    }

    /** Distance, time and next turn on a street route, from the live route state. */
    private fun streetProgressReport(goal: String): String {
        val next = DrishyaState.nextManeuver.takeIf { it.isNotBlank() }
        return com.example.drishya.navigation.GuidancePhraser.progressReport(
            destinationName = goal,
            remainingM = DrishyaState.routeRemainingM.toDouble(),
            etaSeconds = DrishyaState.routeEtaSeconds,
            nextTurn = next,
            nextTurnM = next?.let { DrishyaState.nextManeuverDistanceM.toDouble() }
        )
    }

    private fun askForDestination(prompt: String = "Where would you like to go?") {
        goTo(ConversationState.WAITING_FOR_DESTINATION)
        commandModeRequested = true
        answer(prompt)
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

        // Satellites, not accuracy, are what actually distinguish sky from roof — see
        // EnvironmentDetector.noteFix.
        val satellites = locationProvider.satellitesInFix
        DrishyaState.updateSatellites(satellites)
        environmentDetector.noteFix(accuracy, satellites)
            ?.let { applyEnvironment(it, announce = true) }

        // A street leg that the environment never released. See considerStalledHandoff:
        // silence is the worst answer for someone who cannot look at the screen to find out
        // why the journey they asked for never began.
        if (journey.isAwaitingOutdoorHandoff && awaitingHandoffSinceMs > 0L) {
            val waited = System.currentTimeMillis() - awaitingHandoffSinceMs
            val action = journey.considerStalledHandoff(hasUsableFix(), waited)
            if (action !is com.example.drishya.navigation.JourneyCoordinator.Action.None) {
                VoiceLog.record(
                    VoiceLog.Stage.ACTION,
                    "handoff stalled ${waited}ms; starting street leg anyway"
                )
                awaitingHandoffSinceMs = 0L
                perform(action)
            }
        }

        if (DrishyaState.environment == DrishyaState.Environment.OUTDOOR) {
            compassSensor.updateDeclination(location.latitude, location.longitude, location.altitude.toFloat())
            if (location.hasBearing()) {
                outdoorHeading.noteGpsBearing(location.bearing, location.speed)
            }
            DrishyaState.updateOutdoorHeading(outdoorHeading.current()?.degrees)
        }
    }

    /**
     * Ends the current journey completely, whoever asked for it.
     *
     * There are two ways to cancel — the spoken "stop" and the map screen's button — and
     * they MUST leave the same state behind. They didn't: the spoken one cleared only the
     * goal, so the coordinator kept its leg and its pending street destination and re-armed
     * itself at the next environment change. Cancelling has to mean cancelled, so both
     * callers come through here.
     */
    private fun tearDownNavigation() {
        journey.cancel()
        DrishyaState.setNavigationGoal("NONE")
        DrishyaState.clearOutdoorRoute()
    }

    /**
     * Carries out whatever the journey coordinator decided. Kept in one place so the
     * indoor leg, the outdoor leg and the handoff between them all go through the same
     * code path — the alternative is three near-identical blocks that drift apart.
     */
    private fun perform(action: com.example.drishya.navigation.JourneyCoordinator.Action) {
        when (action) {
            is com.example.drishya.navigation.JourneyCoordinator.Action.RouteIndoor -> {
                speakerManager.speak(action.say, SpeechPriority.NAVIGATION)
                DrishyaState.setNavigationGoal(action.nodeToken)
            }
            is com.example.drishya.navigation.JourneyCoordinator.Action.StartOutdoor -> {
                speakerManager.speak(action.say, SpeechPriority.NAVIGATION)
                DrishyaState.setNavigationGoal(
                    action.destination.name,
                    action.destination.lat,
                    action.destination.lng
                )
            }
            is com.example.drishya.navigation.JourneyCoordinator.Action.Say ->
                speakerManager.speak(action.text, SpeechPriority.NAVIGATION)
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
        else if (metres.roundToInt() <= 1) "1 meter"
        else "${metres.roundToInt()} meters"

    /** Reads out what is around the user, numbered so it can be chosen from by voice. */
    private fun speakNearbyPlaces() {
        if (!placeSearchProvider.isAvailable) {
            answer("Place search isn't set up.")
            return
        }
        if (DrishyaState.currentLatitude == 0.0 && DrishyaState.currentLongitude == 0.0) {
            answer("I don't have your location yet. Step outside and try again.")
            return
        }
        answer("Looking around.")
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
            answer("I couldn't find anything $what.")
            return
        }
        val shortlist = places.take(SPOKEN_RESULTS)
        offeredPlaces = shortlist
        offeredAtMs = System.currentTimeMillis()

        // The whole list is built as ONE utterance. Speaking each entry as its own request
        // is what used to leave a user hearing "Apollo Phar—" before the next call cut in.
        val spoken = shortlist.mapIndexed { index, place ->
            val away = place.distanceM?.let { ", ${it.roundToInt()} meters" } ?: ""
            "${index + 1}. ${place.name}$away"
        }.joinToString(". ")

        // The numbers only mean something while the list is still open, so say so and put
        // the conversation into the state where a bare "number two" is understood.
        goTo(ConversationState.DESTINATION_SELECTION)
        commandModeRequested = true
        answer("$spoken. Say the number to go there.")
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
            answer("I don't have another option for that. Say the place again to search once more.")
            return
        }
        val next = remaining.first()
        // Drop it from the pool so repeating the command keeps moving down the list.
        offeredPlaces = offeredPlaces.filter { !it.name.equals(next.name, true) }
        val away = next.distanceM?.let { ", ${it.roundToInt()} meters away" } ?: ""
        answer("Going to ${next.name}$away instead.")
        startJourneyTo(next.name, next.lat, next.lng)
    }

    /** Acts on "the second one" against the list last read out. */
    private fun handleResultChoice(position: Int?) {
        val fresh = System.currentTimeMillis() - offeredAtMs <= OFFER_VALID_MS
        if (offeredPlaces.isEmpty() || !fresh) {
            answer("I don't have a list open. Say, find, and a place name.")
            return
        }
        val place = position?.let { offeredPlaces.getOrNull(it - 1) }
        if (place == null) {
            answer("That wasn't one of the ${offeredPlaces.size} options.")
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
        // Same rule as the spoken destination guard: a route started mid-recording walks
        // the user away from the building they are surveying. This path comes from the map
        // screen's picker rather than from speech, and it was the one way to arm a journey
        // that the guard never saw — it would then fire by itself at the next handoff.
        if (mapRecorder.isRecording) {
            VoiceLog.record(VoiceLog.Stage.ACTION, "refused journey to $name during recording")
            answer("Still recording. Say, finish mapping, first.")
            return
        }
        val action = journey.requestOutdoorDestination(
            com.example.drishya.navigation.JourneyCoordinator.Destination(name, lat, lng),
            when (DrishyaState.environment) {
                DrishyaState.Environment.OUTDOOR ->
                    com.example.drishya.navigation.EnvironmentDetector.Environment.OUTDOOR
                DrishyaState.Environment.INDOOR ->
                    com.example.drishya.navigation.EnvironmentDetector.Environment.INDOOR
                else -> com.example.drishya.navigation.EnvironmentDetector.Environment.UNKNOWN
            },
            exitToken = resolveExitToken(),
            // A GPS fix at all means the phone can see satellites, which is better evidence
            // of being outdoors than an undecided detector is of being indoors.
            hasUsableFix = hasUsableFix()
        )
        awaitingHandoffSinceMs = if (journey.isAwaitingOutdoorHandoff) System.currentTimeMillis() else 0L
        firebaseManager.addLog("NAVIGATION", "Journey requested to $name (leg=${journey.leg})")
        // The conversation now has a subject. "How far?" and "what's next?" work from here on
        // without the user restating where they are going.
        conversation.rememberDestination(name)
        goTo(ConversationState.NAVIGATING)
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
     * Reads whatever the camera is pointed at: Google Cloud Vision first while online, on-device
     * OCR (English and Hindi, see OnDeviceOcr) when Vision can't answer — see readFrame.
     *
     * Falls back to the last text the continuous OCR lane saw when no fresh frame arrives
     * or the frame has nothing legible.
     */
    private fun handleReadText() {
        // ── Start the camera rather than refusing ──
        //
        // This used to answer "the camera isn't running, open the app and try again" and
        // stop there. That is a useless instruction for the person this app is for: they
        // cannot see whether the app is open, and the service is perfectly capable of
        // binding the camera itself — it does so at startup. Any moment where the bind had
        // not happened yet, or the UI had just released it, turned "read this" into a dead
        // end for no reason.
        if (DrishyaState.requestOcrFrame == null) {
            VoiceLog.record(VoiceLog.Stage.ACTION, "no camera bound for read; starting one")
            visionManager.startCamera(this)
        }

        conversation.transition(ConversationState.READING_TEXT)
        readTextInFlight = true
        answer("Reading text.", SpeechPriority.DIRECT_ANSWER)

        // A Cloud Vision round trip can take longer than this, and silence is indistinguishable
        // from the app having ignored the request when there is no screen to glance at.
        // One reassurance, only if it is actually taking a while.
        lifecycleScope.launch {
            delay(SLOW_READ_NOTICE_MS)
            if (readTextInFlight) {
                speakerManager.queueSpeech(
                    "Still reading. One moment.",
                    SpeechPriority.READING,
                    dedupeKey = "ocr_slow"
                )
            }
        }

        // Ask the camera OWNER for a fresh frame. Scavenging whatever a background lane
        // last cached was the bug: the OCR lane only runs at full rate while navigation
        // wants a sign, and the service's own pipeline is unbound whenever the app is on
        // screen — so "read this" answered "no text detected" almost every time.
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)

        lifecycleScope.launch {
            // Binding CameraX is asynchronous, so the capture hook may not exist for a few
            // hundred milliseconds after the start above. Wait for it rather than giving up
            // on the first look — the whole point of starting the camera was to use it.
            var waited = 0L
            var capture = DrishyaState.requestOcrFrame
            while (capture == null && waited < CAMERA_BIND_WAIT_MS) {
                delay(100L)
                waited += 100L
                capture = DrishyaState.requestOcrFrame
            }

            if (capture == null) {
                VoiceLog.record(VoiceLog.Stage.FAILURE, "camera never bound for read text")
                if (delivered.compareAndSet(false, true)) readFrame(null)
                return@launch
            }

            capture { frame ->
                if (!delivered.compareAndSet(false, true)) {
                    // The timeout below already answered, so nothing downstream will ever
                    // see this frame — and readFrame, which is what normally recycles it,
                    // is not going to run. Release it here or every timed-out read strands
                    // a full-resolution bitmap.
                    if (frame != null && !frame.isRecycled) frame.recycle()
                    return@capture
                }
                lifecycleScope.launch { readFrame(frame) }
            }

            // A frame only arrives if the camera is actually producing them; if it isn't,
            // the user must hear something rather than silence.
            delay(FRAME_WAIT_MS)
            if (delivered.compareAndSet(false, true)) {
                VoiceLog.record(VoiceLog.Stage.FAILURE, "no camera frame within ${FRAME_WAIT_MS}ms")
                readFrame(null)
            }
        }
    }

    /**
     * Describes what the camera sees, in sentences, for a user who can't see it.
     *
     * Says "Looking." at once so the request is acknowledged, one "still looking" if the
     * network is slow, then the description. Spoken on the READING lane: below route
     * guidance, so a "Turn left now" due mid-description still cuts in.
     */
    private fun handleDescribeScene() {
        if (sceneInFlight) {
            answer("Still looking. One moment.")
            return
        }
        if (DrishyaState.requestOcrFrame == null) {
            VoiceLog.record(VoiceLog.Stage.ACTION, "no camera bound for scene; starting one")
            visionManager.startCamera(this)
        }
        sceneInFlight = true
        answer("Looking.")

        lifecycleScope.launch {
            delay(SLOW_SCENE_NOTICE_MS)
            if (sceneInFlight) {
                speakerManager.queueSpeech(
                    "Still looking. One moment.",
                    SpeechPriority.READING,
                    dedupeKey = "scene_slow"
                )
            }
        }

        lifecycleScope.launch {
            val frame = captureFreshFrame()
            val reply = if (frame == null) {
                sceneFallback(com.example.drishya.vision.SceneReply.Reason.NO_CAMERA)
            } else {
                try {
                    when (val result = sceneDescriber.describe(frame)) {
                        is com.example.drishya.vision.SceneDescriber.Result.Success -> result.description
                        is com.example.drishya.vision.SceneDescriber.Result.Failure -> {
                            VoiceLog.record(VoiceLog.Stage.API, "scene description failed: ${result.reason}")
                            sceneFallback(result.reason)
                        }
                    }
                } catch (e: Exception) {
                    Log.w("NavService", "Scene description threw: ${e.message}")
                    sceneFallback(com.example.drishya.vision.SceneReply.Reason.FAILED)
                } finally {
                    if (!frame.isRecycled) frame.recycle()
                }
            }
            sceneInFlight = false
            speakerManager.cancelQueuedByKey("scene_slow")
            firebaseManager.addLog(type = "SCENE_DESCRIPTION", description = reply.take(120))
            answer(reply, SpeechPriority.READING)
            goTo(if (DrishyaState.isNavigating) ConversationState.NAVIGATING else ConversationState.IDLE)
        }
    }

    /**
     * Names the objects in front of the camera using the on-device detector only: no photo
     * leaves the phone and no API is called. Waits for a frame processed AFTER the question,
     * so the answer describes where the camera points now, not a second ago.
     */
    private fun handleWhatObjects() {
        if (DrishyaState.requestOcrFrame == null) {
            VoiceLog.record(VoiceLog.Stage.ACTION, "no camera bound for objects; starting one")
            visionManager.startCamera(this)
        }
        val askedAt = System.currentTimeMillis()
        lifecycleScope.launch {
            var objects: List<com.example.drishya.vision.SeenObject>? = null
            while (objects == null && System.currentTimeMillis() - askedAt < OBJECTS_WAIT_MS) {
                delay(150L)
                objects = visionManager.getRecentObjects(askedAt)
            }
            val tookMs = System.currentTimeMillis() - askedAt
            val reply = if (objects == null) {
                VoiceLog.record(VoiceLog.Stage.FAILURE, "no detector frame within ${OBJECTS_WAIT_MS}ms")
                "The camera isn't ready yet. Ask again in a moment."
            } else {
                VoiceLog.record(
                    VoiceLog.Stage.API,
                    "objects on-device in ${tookMs}ms: ${objects.joinToString { it.label }.ifEmpty { "none" }}"
                )
                com.example.drishya.vision.ObjectInventory.describe(objects)
            }
            firebaseManager.addLog(type = "OBJECTS", description = reply.take(120))
            answer(reply, SpeechPriority.DIRECT_ANSWER)
            goTo(if (DrishyaState.isNavigating) ConversationState.NAVIGATING else ConversationState.IDLE)
        }
    }

    /**
     * Answers a general question through the assistant. Silent while it thinks — unless it
     * takes a while, then one "One moment." — and answered on the direct-answer lane.
     */
    private fun handleAssistantQuestion(question: String) {
        if (assistantInFlight) {
            answer("Still thinking about your last question. One moment.")
            return
        }
        assistantInFlight = true
        VoiceLog.record(VoiceLog.Stage.API, "assistant question: ${question.take(80)}")
        val startedAt = System.currentTimeMillis()

        lifecycleScope.launch {
            delay(SLOW_ASSISTANT_NOTICE_MS)
            if (assistantInFlight) {
                speakerManager.queueSpeech(
                    "One moment.",
                    SpeechPriority.DIRECT_ANSWER,
                    dedupeKey = "assistant_slow"
                )
            }
        }

        lifecycleScope.launch {
            val reply = try {
                when (val r = assistantClient.ask(question, assistantMemory.history())) {
                    is com.example.drishya.assistant.AssistantClient.Result.Success -> {
                        assistantMemory.add(question, r.answer)
                        r.answer
                    }
                    is com.example.drishya.assistant.AssistantClient.Result.Failure ->
                        com.example.drishya.assistant.AssistantReply.failure(r.reason)
                }
            } catch (e: Exception) {
                Log.w("NavService", "Assistant threw: ${e.message}")
                com.example.drishya.assistant.AssistantReply.failure(
                    com.example.drishya.assistant.AssistantReply.Reason.FAILED
                )
            }
            assistantInFlight = false
            speakerManager.cancelQueuedByKey("assistant_slow")
            VoiceLog.record(
                VoiceLog.Stage.API,
                "assistant answered in ${System.currentTimeMillis() - startedAt}ms"
            )
            firebaseManager.addLog(type = "ASSISTANT", description = question.take(80))
            answer(reply, SpeechPriority.DIRECT_ANSWER)
            goTo(if (DrishyaState.isNavigating) ConversationState.NAVIGATING else ConversationState.IDLE)
        }
    }

    private fun sceneFallback(reason: com.example.drishya.vision.SceneReply.Reason): String {
        val obstacle = visionManager.getLatestObstacle()
        return com.example.drishya.vision.SceneReply.fallback(
            reason,
            nearestLabel = obstacle?.label,
            nearestMetres = obstacle?.relativeDistance
        )
    }

    /**
     * One fresh, full-resolution camera frame from whoever owns the camera, or null if none
     * arrives in time. The caller recycles it. Same capture path as "read this": wait for
     * the camera to bind, ask its owner for a frame, and never hang past the frame timeout.
     */
    private suspend fun captureFreshFrame(): android.graphics.Bitmap? {
        var waited = 0L
        var capture = DrishyaState.requestOcrFrame
        while (capture == null && waited < CAMERA_BIND_WAIT_MS) {
            delay(100L)
            waited += 100L
            capture = DrishyaState.requestOcrFrame
        }
        if (capture == null) {
            VoiceLog.record(VoiceLog.Stage.FAILURE, "camera never bound for frame capture")
            return null
        }
        val result = kotlinx.coroutines.CompletableDeferred<android.graphics.Bitmap?>()
        capture { frame ->
            // A frame that arrives after the timeout has nobody waiting: release it.
            if (!result.complete(frame) && frame != null && !frame.isRecycled) frame.recycle()
        }
        val frame = kotlinx.coroutines.withTimeoutOrNull(FRAME_WAIT_MS) { result.await() }
        if (frame == null) {
            result.cancel()
            VoiceLog.record(VoiceLog.Stage.FAILURE, "no camera frame within ${FRAME_WAIT_MS}ms")
        }
        return frame
    }

    /**
     * Reads [frame] with Google Cloud Vision first (DOCUMENT_TEXT_DETECTION, English + Hindi
     * hints): better than the on-device model on angled, low-contrast and stylised text.
     * Whenever Vision can't answer — offline, no key, HTTP error, timeout, or no text found —
     * it runs on-device OCR (ML Kit) instead, and failing that uses the most recent text the
     * continuous OCR lane saw. The user always hears something.
     */
    private suspend fun readFrame(frame: android.graphics.Bitmap?) {
        if (frame != null && cloudVisionOcr.isAvailable) {
            if (!Network.isOnline(this)) {
                VoiceLog.record(VoiceLog.Stage.API, "offline; skipping Cloud Vision, using on-device OCR")
            } else {
                val startedAt = System.currentTimeMillis()
                // Blocking HTTP call: off the main thread. CloudVisionOcr does not recycle the
                // frame, so it is still there for the on-device fallback below.
                val cloud = withContext(Dispatchers.IO) {
                    try {
                        cloudVisionOcr.read(frame)
                    } catch (e: Exception) {
                        Log.w("NavService", "Cloud Vision threw: ${e.message}")
                        null
                    }
                }
                val tookMs = System.currentTimeMillis() - startedAt
                if (cloud != null && !cloud.isEmpty) {
                    if (!frame.isRecycled) frame.recycle()
                    readTextInFlight = false
                    speakerManager.cancelQueuedByKey("ocr_slow")
                    VoiceLog.record(
                        VoiceLog.Stage.API,
                        "OCR via Cloud Vision in ${tookMs}ms (${cloud.locale}): ${cloud.wordCount} words, " +
                            "confidence ${cloud.confidence}"
                    )
                    firebaseManager.addLog(
                        type = "TEXT_READING",
                        description = "Read via Cloud Vision: ${cloud.block.take(120)}"
                    )
                    answer(readTextReply(cloud.block, cloud.confidence), SpeechPriority.READING)
                    goTo(if (DrishyaState.isNavigating) ConversationState.NAVIGATING else ConversationState.IDLE)
                    return
                }
                VoiceLog.record(
                    VoiceLog.Stage.API,
                    "Cloud Vision gave no text after ${tookMs}ms (failed or nothing legible); using on-device OCR"
                )
            }
        }

        val ocr = if (frame != null) {
            try {
                onDeviceOcr.read(frame)
            } catch (e: Exception) {
                Log.w("NavService", "On-device OCR threw: ${e.message}")
                null
            } finally {
                // Only now: ML Kit reads the bitmap until its task completes.
                if (!frame.isRecycled) frame.recycle()
            }
        } else null

        readTextInFlight = false
        // Whatever "still reading" was queued is now stale news; it must not be spoken
        // after the answer it was apologising for.
        speakerManager.cancelQueuedByKey("ocr_slow")

        // The continuous lane's text arrives over the shared vision bus, so it is available
        // whichever pipeline owns the camera.
        val fresh = ocr?.takeIf { it.lines.isNotEmpty() }
        val block = fresh?.block ?: lastSeenOcrText
        val source = if (fresh != null) "fresh frame" else "last seen"
        VoiceLog.record(
            VoiceLog.Stage.API,
            "OCR on-device ($source, ${fresh?.script}): ${fresh?.wordCount ?: 0} words, " +
                "confidence ${fresh?.confidence}"
        )
        firebaseManager.addLog(
            type = "TEXT_READING",
            description = "Read on-device ($source): ${block.take(120)}"
        )
        answer(readTextReply(block, fresh?.confidence), SpeechPriority.READING)
        goTo(if (DrishyaState.isNavigating) ConversationState.NAVIGATING else ConversationState.IDLE)
    }

    /**
     * Shapes raw OCR into something a person can act on.
     *
     * Two things beyond the shaping SpokenText does. The reply says "I can read this",
     * because the user cannot see what the camera is pointed at and needs to know the words
     * are coming from the world rather than from the app. And when the OCR reports low
     * confidence it says so — presenting a shaky guess in the same voice as a certain one is
     * the failure mode that gets somebody walking through the wrong door.
     */
    private fun readTextReply(raw: String, confidence: Float?): String {
        val spoken = com.example.drishya.vision.SpokenText.forSpeech(raw)
        if (spoken.isBlank()) {
            return "I can't find any clear text. Try moving the camera closer, or straight on."
        }
        return if (confidence != null && confidence < LOW_OCR_CONFIDENCE) {
            "I can only read part of this: $spoken That's all that's clear."
        } else {
            "I can read this: $spoken"
        }
    }

    /**
     * Turns spoken obstacle alerts on or off and remembers the choice. Route guidance,
     * face announcements and every voice command keep working either way — this is the
     * object lane only, which is the part users ask to be rid of.
     */
    private fun setObstacleAlerts(enabled: Boolean): String {
        announcerPolicy.obstacleAlertsEnabled = enabled
        // "Start object alerts" is the explicit opt-in to calm object naming too, which is
        // off by default (see AnnouncerPolicy.ambientNamingEnabled); "stop" turns both off.
        announcerPolicy.ambientNamingEnabled = enabled
        getSharedPreferences("drishya_audio", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_OBSTACLE_ALERTS, enabled)
            .putBoolean(PREF_AMBIENT_NAMING, enabled)
            .apply()
        firebaseManager.addLog("SYSTEM", "Obstacle alerts ${if (enabled) "enabled" else "muted"}")
        return if (enabled) {
            "Object alerts on. I'll name things in front of you as you go."
        } else {
            "Object alerts off. I'll still guide you and tell you who's around. " +
                "Say, start object alerts, to turn them back on."
        }
    }

    private fun startMapRecording(): String {
        if (mapRecorder.isRecording) {
            return "Already recording."
        }
        // Any active route would fight the recorder for the step stream. Clearing the GOAL
        // alone left the journey coordinator holding its pending street destination, so
        // walking out of the building mid-survey handed off to it and started guiding the
        // user away — the very thing the voice guard below refuses to do on request.
        tearDownNavigation()

        // The heading baseline must be the user's facing RIGHT NOW: every recorded
        // coordinate is relative to it, and so is the map that comes out.
        stepDetector.resetHeading()
        val result = mapRecorder.start(defaultAnchorName)
        return if (result is com.example.drishya.mapping.MapRecorder.MarkResult.Added) {
            firebaseManager.addLog(type = "MAPPING", description = "Map recording started")
            // Kept short on purpose: during a recording every extra word delays the next
            // mark, and the full instructions are on screen in the Map tab.
            val message = "Recording. At each place say, mark, and its name."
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
            answer("Not recording. Say, start mapping.")
            return
        }
        val response = when (val result = mapRecorder.mark(rawName)) {
            is com.example.drishya.mapping.MapRecorder.MarkResult.Added -> {
                // Rounded UP, the way IndoorRouter words "walk N meters": rounding to nearest
                // made a 5.2 m leg confirm as "5 meters" while recording and then guide as
                // "Walk 6 meters" on the same map (field log, Dec 2026).
                val metres = kotlin.math.ceil(result.distanceFromPreviousM.toDouble()).toInt()
                firebaseManager.addLog(
                    type = "MAPPING",
                    description = "Marked ${result.mark.displayName} at (%.1f, %.1f)".format(
                        result.mark.x, result.mark.y
                    )
                )
                // Reading the measured distance back is the user's only way to catch a
                // bad stride estimate while they can still redo the walk.
                //
                // Kept short on purpose: the microphone is closed while this is spoken, and
                // "kitchen. 4 meters. 3 places." left a ~4 s deaf gap after every mark, so the
                // next "mark …" was often said into it and lost (field log, Dec 2026). The
                // running count is still one question away: "how many places?".
                val name = result.mark.displayName.replaceFirstChar { it.uppercaseChar() }
                when {
                    metres <= 0 -> "$name."
                    metres == 1 -> "$name, 1 meter."
                    else -> "$name, $metres meters."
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
        answer(response)

        // ── Settle back into MAPPING, or only the FIRST place could ever be named ──
        //
        // This handler returns early from the command dispatch, so it never reaches the
        // block that normally moves PROCESSING_COMMAND back to a resting state. The
        // conversation therefore stayed in PROCESSING_COMMAND after a mark — and
        // PROCESSING_COMMAND does not accept follow-ups, which is the only reason a bare
        // room name is read as a name at all while recording. The result was a recording
        // that took its first place and went deaf to every one after it: "kitchen" came
        // back UNKNOWN, failed the wake-word gate, and was dropped in silence.
        if (mapRecorder.isRecording) goTo(ConversationState.MAPPING)
    }

    /**
     * Speaks the outcome of saving a map, and only restarts the service once the user has
     * actually heard it. [finishMapRecording] reports whether a restart is owed.
     */
    private fun handleFinishMapping() {
        val (message, savedNewMap) = finishMapRecording()
        publishMappingStatus(message)
        if (savedNewMap) {
            answer(message) { restartSelfForNewMap() }
        } else {
            answer(message)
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
            goTo(ConversationState.IDLE)
            answer("Outdoor place search isn't set up. I can only navigate places on the indoor map.")
            return
        }
        if (DrishyaState.currentLatitude == 0.0 && DrishyaState.currentLongitude == 0.0) {
            goTo(ConversationState.IDLE)
            answer("I don't have your location yet. Step outside or wait a moment, then try again.")
            return
        }

        goTo(ConversationState.SEARCHING_DESTINATION)
        answer("Looking for $query.")
        placeSearchProvider.searchPlaces(
            query = query,
            nearLat = DrishyaState.currentLatitude,
            nearLng = DrishyaState.currentLongitude,
            limit = SPOKEN_RESULTS
        ) { places ->
            if (places.isEmpty()) {
                // Never the API's words. "I couldn't find that place" is something the user
                // can act on; a status code is not.
                VoiceLog.record(VoiceLog.Stage.API, "place lookup returned nothing for \"$query\"")
                firebaseManager.addLog(type = "NAVIGATION", description = "Place lookup failed: $query")
                askForDestination(
                    "I couldn't find $query nearby. Which place would you like?"
                )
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

            // ONE complete sentence, assembled before a word of it is spoken.
            //
            // This is the fix for half-announced places. It was never a TTS bug: the app
            // spoke "Looking for Apollo Pharmacy", then spoke the result, and the second
            // call flushed the first mid-word. Whether the user heard a whole place name
            // depended on how fast the network answered. Both messages are now queued and
            // each is spoken to its end.
            val away = nearest.distanceM?.let { ", ${it.roundToInt()} meters away" } ?: ""
            // No "say next option for a different one" tacked on. The user is being told
            // where they are being taken, at the moment a street journey starts; offering
            // an alternative in the same breath makes the sentence longer for everyone in
            // order to advertise a command to the few who want it. "Next option" still
            // works whenever it is spoken — it simply is not recited unprompted.
            answer("Going to ${nearest.name}$away.")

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
                // One fix a second while a street route is being guided, five otherwise.
                locationProvider.setNavigationMode(
                    DrishyaState.isNavigating &&
                        (DrishyaState.destinationLatitude != 0.0 || DrishyaState.destinationLongitude != 0.0)
                )
                if (!DrishyaState.isSimulationMode) {
                    DrishyaState.updateLocation(
                        latitude = location.latitude,
                        longitude = location.longitude,
                        accuracy = location.accuracy,
                        speed = location.speed
                    )
                    onLocationFix(location)
                    navigationEngine.processLocationUpdate(
                        latitude = location.latitude,
                        longitude = location.longitude,
                        accuracyM = if (location.hasAccuracy()) location.accuracy else 50f
                    )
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
        wakeWordListener.release()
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
