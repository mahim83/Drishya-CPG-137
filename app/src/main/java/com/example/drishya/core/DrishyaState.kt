package com.example.drishya.core

import android.util.Log
import java.util.concurrent.atomic.AtomicInteger

/**
 * Global thread-safe state container for the Drishya Navigation System.
 * Holds user navigation targets, active goals, and current GPS locations.
 */
object DrishyaState {
    
    private const val TAG = "DrishyaState"

    @Volatile
    var activeGoal: String = "NONE"
        private set

    @Volatile
    var isNavigating: Boolean = false
        private set

    @Volatile
    var isSimulationMode: Boolean = false
        private set

    @Volatile
    var currentLatitude: Double = 0.0
        private set

    @Volatile
    var currentLongitude: Double = 0.0
        private set

    @Volatile
    var currentAccuracy: Float = 0.0f
        private set

    @Volatile
    var currentSpeed: Float = 0.0f
        private set

    @Volatile
    var destinationLatitude: Double = 0.0
        private set

    @Volatile
    var destinationLongitude: Double = 0.0
        private set

    @Volatile
    var totalSteps: Int = 0
        private set

    @Volatile
    var totalDistanceMeters: Float = 0.0f
        private set



    @Volatile
    var currentDirection: String = "Facing Forward"
        private set

    /** Latest spoken navigation instruction, mirrored here so the UI can display it. */
    @Volatile
    var currentInstruction: String = ""
        private set

    /** Dead-reckoned indoor position in meters relative to the lobby, mirrored for the UI. */
    @Volatile
    var indoorX: Float = 0f
        private set

    @Volatile
    var indoorY: Float = 0f
        private set

    @Synchronized
    fun updateInstruction(text: String) {
        currentInstruction = text
    }

    @Synchronized
    fun updateIndoorPosition(x: Float, y: Float) {
        indoorX = x
        indoorY = y
    }

    /**
     * True while the speech recognizer is capturing the user's voice. All non-emergency
     * app speech is muted during capture (see SpeakerManager) — the navigation service's
     * periodic announcements were talking over the microphone and drowning commands.
     */
    @Volatile
    var isVoiceCaptureActive: Boolean = false
        private set

    fun setVoiceCaptureActive(active: Boolean) {
        isVoiceCaptureActive = active
    }

    /**
     * True while the TTS engine is actually producing sound. The always-on listening
     * loop waits for this to clear before reopening the microphone, so the recognizer
     * never captures the tail of the app's own spoken response as if it were a command.
     */
    @Volatile
    var isTtsSpeaking: Boolean = false
        private set

    fun setTtsSpeaking(speaking: Boolean) {
        isTtsSpeaking = speaking
    }

    /**
     * True while the user has told the always-on mic to stand down ("stop listening").
     * The continuous loop idles while this is set; any manual trigger — screen tap,
     * volume long-press, headset button — clears it and resumes hands-free listening.
     */
    @Volatile
    var isListeningPaused: Boolean = false
        private set

    fun setListeningPaused(paused: Boolean) {
        isListeningPaused = paused
    }

    /**
     * Invoked whenever a new navigation goal is activated, so the navigation engine can
     * announce the route immediately instead of waiting for the user's next step or GPS
     * tick. Registered by NavigationForegroundService while it is running.
     */
    @Volatile
    var onGoalActivated: (() -> Unit)? = null

    /**
     * Asks the UI layer to open the microphone hands-free (beep + listen). Fired by the
     * navigation engine right after the LOST announcement finishes — a lost blind user
     * told to "say your destination again" must not have to find and tap the screen.
     * Registered by MainActivity while it is alive.
     */
    @Volatile
    var onVoiceCaptureRequested: (() -> Unit)? = null

    /**
     * Fired by SpeakerManager/EarconPlayer right before the app makes ANY sound. The
     * navigation service uses it to hand the audio path back from passive listening:
     * cancel the open recognizer session (a cancel is silent — no end tone) and restore
     * the media stream that passive listening keeps muted to suppress recognizer beeps.
     * Without this handoff, guidance spoken during a passive session would be muted.
     */
    @Volatile
    var onAppAudioStarting: (() -> Unit)? = null

    /**
     * ── Shared vision bus ──
     * CameraX allows exactly ONE owner of the camera per process, and binding a preview
     * calls unbindAll() — so whenever the UI is open, the ACTIVITY's vision pipeline runs
     * and the service's is unbound. The service owns speech, so without this bridge no
     * detection made while the screen is on could ever be announced (field-reported as
     * "it never says the name"). The activity's pipeline forwards its detections here;
     * the service registers the handlers that speak.
     */
    @Volatile
    var onFacesSeen: ((List<com.example.drishya.vision.FaceSighting>) -> Unit)? = null

    @Volatile
    var onObstacleSeen: ((com.example.drishya.vision.DetectionResult) -> Unit)? = null

    @Volatile
    var onTextSeen: ((String) -> Unit)? = null

    /**
     * Fired when the UI releases the camera (activity paused/destroyed) so the service can
     * re-bind its own analysis pipeline — otherwise background vision stays dead for the
     * rest of the session after the user opens the app even once.
     */
    @Volatile
    var onUiCameraReleased: (() -> Unit)? = null

    /**
     * Captures one camera frame on demand, registered by whichever VisionManager currently
     * holds the camera. Without this, "read this" looked for a frame on the service's own
     * pipeline — which is unbound whenever the app is on screen — and always answered
     * "no text detected".
     */
    @Volatile
    var requestOcrFrame: ((onFrame: (android.graphics.Bitmap?) -> Unit) -> Unit)? = null

    /**
     * Satellites used in the current fix, or 0 when the position did not come from GNSS.
     *
     * Exposed because a position is not trustworthy just because it carries a small accuracy
     * figure. A WiFi-derived fix can be labelled 20 m and still sit a street away, and the
     * user has no way to notice that from a spoken answer — so the app has to know the
     * difference and say so.
     */
    @Volatile
    var satellitesInFix: Int = 0
        private set

    /** True when the position came from real satellites rather than network triangulation. */
    val hasSatelliteFix: Boolean
        get() = satellitesInFix >= MIN_SATELLITES_FOR_FIX

    fun updateSatellites(count: Int) {
        satellitesInFix = count
    }

    /** Geometric minimum for a 3D GNSS solution; below this the fix came from elsewhere. */
    const val MIN_SATELLITES_FOR_FIX = 4

    /**
     * ── Camera ownership arbitration ──
     * One process, one camera, and every bind starts with unbindAll() — so an instance that
     * bound earlier can be torn down by a later one WITHOUT EVER KNOWING. That is how the
     * HUD viewfinder ended up black: the service re-bound its analysis pipeline while the
     * activity was paused, silently dropping the preview use case, and nothing rebound it
     * when the user came back.
     *
     * Each successful bind claims a new generation. An instance whose claim is still current
     * knows its use cases are alive and skips a redundant rebind — which matters, because a
     * needless rebind closes and reopens the camera device and costs the user roughly a
     * second of black screen every time.
     */
    private val cameraBindGeneration = AtomicInteger(0)

    val currentCameraGeneration: Int get() = cameraBindGeneration.get()

    fun claimCameraGeneration(): Int = cameraBindGeneration.incrementAndGet()

    /**
     * True while the on-screen viewfinder holds the camera. The service must not bind over a
     * live preview — that leaves the user staring at a black HUD for no gain, since the
     * activity's pipeline already forwards every detection through the vision bus above.
     */
    @Volatile
    var uiOwnsCamera: Boolean = false

    // ── Outdoor navigation ──

    /** Which world the user is in; decides which engine guides them. */
    enum class Environment { UNKNOWN, INDOOR, OUTDOOR }

    @Volatile
    var environment: Environment = Environment.UNKNOWN
        private set

    /** True while the user has pinned the mode themselves. */
    @Volatile
    var environmentPinned: Boolean = false
        private set

    @Synchronized
    fun updateEnvironment(env: Environment, pinned: Boolean) {
        environment = env
        environmentPinned = pinned
    }

    /** Absolute facing in true-north degrees, or null when not known well enough to use. */
    @Volatile
    var outdoorHeadingDeg: Float? = null
        private set

    /** The walking route currently being followed, for the map to draw. */
    @Volatile
    var outdoorRoutePath: List<Pair<Double, Double>> = emptyList()
        private set

    /** The next maneuver's spoken text, and how far away it is. */
    @Volatile
    var nextManeuver: String = ""
        private set

    @Volatile
    var nextManeuverDistanceM: Float = 0f
        private set

    /** The next maneuver's kind (a ManeuverType name), so the map can draw its arrow. */
    @Volatile
    var nextManeuverType: String = ""
        private set

    /** How far along the route the walker is, so the map can grey out what's behind them. */
    @Volatile
    var routeAlongM: Float = 0f
        private set

    /** Whole-route remaining figures, for the bottom sheet. */
    @Volatile
    var routeRemainingM: Float = 0f
        private set

    @Volatile
    var routeEtaSeconds: Int = 0
        private set

    @Volatile
    var destinationName: String = ""
        private set

    @Volatile
    var destinationLatLng: Pair<Double, Double>? = null
        private set

    @Synchronized
    fun updateOutdoorHeading(degrees: Float?) {
        outdoorHeadingDeg = degrees
    }

    @Synchronized
    fun updateOutdoorRoute(
        path: List<Pair<Double, Double>>,
        remainingM: Float,
        etaSeconds: Int,
        destination: String,
        destinationAt: Pair<Double, Double>?
    ) {
        outdoorRoutePath = path
        routeRemainingM = remainingM
        routeEtaSeconds = etaSeconds
        destinationName = destination
        destinationLatLng = destinationAt
    }

    /**
     * Counts the route down as the user walks it. Separate from [updateOutdoorRoute],
     * which only runs when a route is fetched — the remaining distance has to change on
     * every fix, or the figure the user hears is whatever it was at the front door.
     */
    @Synchronized
    fun updateOutdoorProgress(remainingM: Float, etaSeconds: Int, alongM: Float = 0f) {
        routeRemainingM = remainingM
        routeEtaSeconds = etaSeconds
        routeAlongM = alongM
    }

    @Synchronized
    fun updateNextManeuver(text: String, distanceM: Float, type: String = "") {
        nextManeuver = text
        nextManeuverDistanceM = distanceM
        nextManeuverType = type
    }

    @Synchronized
    fun clearOutdoorRoute() {
        outdoorRoutePath = emptyList()
        routeRemainingM = 0f
        routeEtaSeconds = 0
        nextManeuver = ""
        nextManeuverDistanceM = 0f
        nextManeuverType = ""
        routeAlongM = 0f
        destinationName = ""
        destinationLatLng = null
    }

    /** Asks the service to start outdoor navigation to a searched place. */
    @Volatile
    var onOutdoorDestinationChosen: ((String, Double, Double) -> Unit)? = null

    /** Asks the service to stop whatever navigation is running. */
    @Volatile
    var onStopNavigation: (() -> Unit)? = null

    /**
     * Camera commands the map should carry out, issued by VOICE.
     *
     * Posted as a one-shot rather than called directly, because the map screen may not
     * exist when the command is spoken — the service runs with the app closed. The screen
     * consumes the pending action when it next polls; if nothing is listening, the action
     * simply expires, which is the correct outcome for "zoom in" with no map on screen.
     */
    enum class MapAction { RECENTER, ZOOM_IN, ZOOM_OUT }

    @Volatile
    private var pendingMapAction: MapAction? = null

    @Synchronized
    fun requestMapAction(action: MapAction) {
        pendingMapAction = action
    }

    /** Takes the pending action, clearing it so it is performed exactly once. */
    @Synchronized
    fun consumeMapAction(): MapAction? {
        val action = pendingMapAction
        pendingMapAction = null
        return action
    }

    /**
     * Lets the UI drive the map recorder directly, with the same tokens voice produces
     * ("START_MAPPING", "MARK_PLACE:Kitchen", "FINISH_MAPPING", "CANCEL_MAPPING").
     *
     * Recording is operated by someone who can see the screen, and speech recognition is
     * the least reliable link in the chain — a mis-heard command shouldn't be able to cost
     * someone a whole walk through a building. Registered by the service while it runs.
     */
    @Volatile
    var onMappingCommand: ((String) -> Unit)? = null

    // ── Map recording status ──
    // Mirrored for the UI and the notification. A spoken confirmation is heard once and
    // then gone; without a PERSISTENT signal, a "start mapping" that never registered only
    // reveals itself several rooms later, after the walk is already wasted.

    @Volatile
    var isMappingActive: Boolean = false
        private set

    /** Places marked so far, in the order they were recorded. */
    @Volatile
    var mappedPlaces: List<String> = emptyList()
        private set

    /** The last thing the recorder said, so the screen shows what the ear just heard. */
    @Volatile
    var lastMappingMessage: String = ""
        private set

    /** A point in the recorder's frame: metres right (+x) and forward (+y) of the anchor. */
    data class MapPoint(val x: Float, val y: Float, val label: String = "")

    /** Downsampled breadcrumb of the walk so far, for the live on-screen map. */
    @Volatile
    var mappingPath: List<MapPoint> = emptyList()
        private set

    /** Named places recorded so far, with their coordinates. */
    @Volatile
    var mappingMarks: List<MapPoint> = emptyList()
        private set

    /** Where the user is right now, in the same frame. */
    @Volatile
    var mappingPosition: MapPoint = MapPoint(0f, 0f)
        private set

    /** Every metre walked this recording — the user's own reality check on the stride
     * estimate, since they usually know roughly how far a corridor is. */
    @Volatile
    var mappingTotalDistanceM: Float = 0f
        private set

    /** Metres since the last mark: what the next announced distance will be. */
    @Volatile
    var mappingSinceMarkM: Float = 0f
        private set

    @Synchronized
    fun updateMappingStatus(active: Boolean, places: List<String>, message: String = lastMappingMessage) {
        isMappingActive = active
        mappedPlaces = places
        lastMappingMessage = message
        if (!active) {
            mappingPath = emptyList()
            mappingMarks = emptyList()
            mappingPosition = MapPoint(0f, 0f)
            mappingTotalDistanceM = 0f
            mappingSinceMarkM = 0f
        }
    }

    /** High-frequency geometry update (once per stride); does not touch the text status. */
    @Synchronized
    fun updateMappingGeometry(
        path: List<MapPoint>,
        marks: List<MapPoint>,
        position: MapPoint,
        totalDistanceM: Float = mappingTotalDistanceM,
        sinceMarkM: Float = mappingSinceMarkM
    ) {
        mappingPath = path
        mappingMarks = marks
        mappingPosition = position
        mappingTotalDistanceM = totalDistanceM
        mappingSinceMarkM = sinceMarkM
    }

    /**
     * When a face was last RECOGNIZED by name, by either pipeline. The obstacle alert uses
     * it to stay quiet about "person ahead" while the face lane is already naming that
     * person — hearing "Rahul is coming toward you" and "person ahead" about the same human
     * is exactly the noise a blind user does not need.
     */
    @Volatile
    var lastNamedFaceSeenAt = 0L
        private set

    fun markNamedFaceSeen() {
        lastNamedFaceSeenAt = System.currentTimeMillis()
    }

    /** True while the navigation service is registered to announce new goals itself. */
    val hasGoalListener: Boolean
        get() = onGoalActivated != null

    @Synchronized
    fun updateDirection(direction: String) {
        currentDirection = direction
    }

    /**
     * Updates the active navigation goal and coordinates.
     */
    fun setNavigationGoal(goal: String, destLat: Double = 0.0, destLng: Double = 0.0) {
        val activated = synchronized(this) {
            activeGoal = goal
            if (goal == "NONE" || goal == "UNKNOWN") {
                isNavigating = false
                destinationLatitude = 0.0
                destinationLongitude = 0.0
                Log.d(TAG, "Navigation goal cleared")
                false
            } else {
                isNavigating = true
                destinationLatitude = destLat
                destinationLongitude = destLng
                Log.d(TAG, "Navigation goal set to: $goal ($destLat, $destLng)")
                true
            }
        }
        // Notify outside the lock so listener work (route planning, TTS) can't deadlock
        // against other threads that take this lock.
        if (activated) {
            onGoalActivated?.invoke()
        }
    }

    /**
     * Sets whether simulation mode is enabled.
     */
    @Synchronized
    fun setSimulationMode(enabled: Boolean) {
        isSimulationMode = enabled
        Log.d(TAG, "Simulation Mode set to: $enabled")
    }

    /**
     * Updates user's current location details.
     */
    @Synchronized
    fun updateLocation(latitude: Double, longitude: Double, accuracy: Float, speed: Float) {
        currentLatitude = latitude
        currentLongitude = longitude
        currentAccuracy = accuracy
        currentSpeed = speed
        Log.v(TAG, "Location updated: ($latitude, $longitude), Accuracy: ${accuracy}m, Speed: ${speed}m/s")
    }

    /**
     * Increments the total step count.
     */
    @Synchronized
    fun incrementStepCount(strideM: Float) {
        totalSteps++
        // ── One stride length, not two ──
        //
        // This used to add a hardcoded 0.65 m per step while the recorder and the router
        // measured with StepDetector.strideLengthM — 0.6 m by default, and continuously
        // re-calibrated from OCR landmark fixes down to 0.4 or up to 1.1. So the distance
        // shown and spoken disagreed with the distance actually navigated, by whatever the
        // calibration had drifted to. The caller passes the real one.
        totalDistanceMeters += strideM
    }

    /**
     * Safely clears all navigating state.
     */
    @Synchronized
    fun clear() {
        activeGoal = "NONE"
        isNavigating = false
        currentLatitude = 0.0
        currentLongitude = 0.0
        currentAccuracy = 0.0f
        currentSpeed = 0.0f
        destinationLatitude = 0.0
        destinationLongitude = 0.0
        totalSteps = 0
        totalDistanceMeters = 0.0f
        isSimulationMode = false
        currentDirection = "Facing Forward"
        currentInstruction = ""
        indoorX = 0f
        indoorY = 0f
        isVoiceCaptureActive = false
        isTtsSpeaking = false
        isListeningPaused = false
        Log.d(TAG, "State cleared completely")
    }
}
