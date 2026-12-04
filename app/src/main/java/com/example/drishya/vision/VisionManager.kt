package com.example.drishya.vision

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.drishya.core.DrishyaState
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Manages the CameraX lifecycle, initializing the camera provider, and routing 
 * real-time frames into the text extraction analysis pipeline.
 */
class VisionManager private constructor(private val context: Context) {

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val textReader = TextReader()
    private val objectDetector = YoloObjectDetector(context)
    val faceRecognizer = FaceRecognizer(context)

    @Volatile
    private var latestOcrText: String = ""

    /** Last frame the OCR lane processed, kept for on-demand Cloud Vision reads. */
    private var latestOcrBitmap: Bitmap? = null

    /**
     * A one-shot request for the NEXT frame, whatever lane is due.
     *
     * "Read this" must not depend on what a background lane happened to cache: the OCR
     * lane only runs at full rate while navigation says a sign would be useful, so when a
     * user simply points the phone at a notice and asks, there may be no recent frame at
     * all. This takes one on demand.
     */
    @Volatile
    private var frameRequest: ((Bitmap?) -> Unit)? = null

    @Volatile
    private var latestOcrBitmapAt = 0L

    @Volatile
    private var latestObstacle: DetectionResult? = null

    @Volatile
    private var latestFaces: List<FaceSighting> = emptyList()

    @Volatile
    private var latestFacesAt = 0L

    var onObstacleDetected: ((DetectionResult) -> Unit)? = null
    var onTextDetected: ((String) -> Unit)? = null
    var onFacesDetected: ((List<FaceSighting>) -> Unit)? = null

    /**
     * Tells the frame scheduler when OCR is worth camera time RIGHT NOW (relocalizing
     * after getting lost, approaching the destination sign). When null (UI/preview
     * instances), frames alternate 1:1 as before. When set (navigation service), hazard
     * detection gets 3 of every 4 frames while cruising — obstacle alerts are the
     * time-critical consumer — and OCR is boosted back to 1:1 only while it can
     * actually fix the position estimate.
     */
    @Volatile
    var ocrDemand: (() -> Boolean)? = null

    private var frameCount = 0
    private var lastFrameTime = 0L

    // Per-lane pacing (see the analyzer): each lane runs when it is due, in priority order.
    private var lastFaceRunAt = 0L
    private var lastObstacleRunAt = 0L
    private var lastOcrRunAt = 0L

    // What this instance currently has bound, and the generation its bind claimed. A
    // generation that is no longer current means some other instance called unbindAll()
    // and our use cases are gone — see DrishyaState.claimCameraGeneration.
    @Volatile
    private var boundGeneration = -1

    @Volatile
    private var boundOwner: LifecycleOwner? = null

    @Volatile
    private var boundPreview: PreviewView? = null

    // The same request already on its way to the camera. Acquiring the provider is async,
    // so without this a second caller arriving before the first bind lands sees "not bound
    // yet" and queues an identical bind — which restarts the camera device and pushes the
    // first frame out by another second.
    @Volatile
    private var pendingOwner: LifecycleOwner? = null

    @Volatile
    private var pendingPreview: PreviewView? = null

    @Volatile
    private var bindInFlight = false

    /**
     * Binds the CameraX ImageAnalysis use case to the lifecycle owner.
     * Processes frames on a dedicated background thread executor to prevent UI thread lag.
     *
     * Calling this again with the same owner and preview is a no-op while that binding is
     * live OR still in flight. Callers therefore don't have to track whether the camera is
     * already running: the UI can safely re-assert ownership every time it resumes, and the
     * cost of an unnecessary call is nothing rather than a camera device restart.
     */
    fun startCamera(lifecycleOwner: LifecycleOwner, previewView: PreviewView? = null) {
        val alreadyLive = boundGeneration == DrishyaState.currentCameraGeneration &&
            boundOwner === lifecycleOwner &&
            boundPreview === previewView
        val alreadyRequested = bindInFlight &&
            pendingOwner === lifecycleOwner &&
            pendingPreview === previewView
        if (alreadyLive || alreadyRequested) {
            return
        }

        pendingOwner = lifecycleOwner
        pendingPreview = previewView
        bindInFlight = true

        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)

        cameraProviderFuture.addListener({
            // This request is no longer pending however it ends — a failed bind must not
            // leave the flag stuck, or every later attempt would be silently swallowed.
            bindInFlight = false

            val cameraProvider = try {
                cameraProviderFuture.get()
            } catch (e: Exception) {
                Log.e("VisionManager", "Failed to retrieve ProcessCameraProvider: ${e.message}")
                return@addListener
            }

            // Re-check ownership HERE, not at the call site. Getting the camera provider is
            // asynchronous, so a headless bind requested before the viewfinder existed can
            // still land after it — which unbinds the preview the user is looking at and
            // costs a full camera restart to recover. The viewfinder wins; the service gets
            // the same detections through the shared vision bus regardless.
            if (previewView == null && DrishyaState.uiOwnsCamera) {
                Log.d("VisionManager", "Skipping headless bind — viewfinder owns the camera")
                return@addListener
            }

            // Set up image analyzer with backpressure strategy to drop older frames
            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()

            imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                // Strict Flag Check: If simulation mode is active, completely skip real frame processing
                // to prevent background thread conflicts and ghost warning triggers.
                if (DrishyaState.isSimulationMode) {
                    imageProxy.close()
                    return@setAnalyzer
                }

                // Frame pump. Fast enough that each lane below can hit its own cadence;
                // the per-lane timers (not this) are what limit actual inference cost.
                val currentTime = System.currentTimeMillis()
                val frameIntervalMs = if (com.example.drishya.core.DrishyaState.isNavigating) 160L else 250L
                if (currentTime - lastFrameTime < frameIntervalMs) {
                    imageProxy.close()
                    return@setAnalyzer
                }
                lastFrameTime = currentTime

                // Serve an on-demand capture before lane selection, so it is never starved
                // by the face/obstacle schedule. Converting does not consume the proxy, so
                // the frame still goes through its normal lane below.
                frameRequest?.let { pending ->
                    frameRequest = null
                    val captured = try {
                        uprightBitmap(imageProxy)
                    } catch (e: Exception) {
                        Log.w("VisionManager", "On-demand frame capture failed: ${e.message}")
                        null
                    }
                    pending(captured)
                }

                // One analyzer per frame (they'd fight over closing the same ImageProxy),
                // so lanes are chosen by WHAT IS DUE, in priority order. The old
                // fixed-rotation scheme starved faces to one scan every ~6 seconds while
                // idle, which is why recognition felt slow and unreliable.
                val faceDue = currentTime - lastFaceRunAt >= FACE_INTERVAL_MS
                val ocrWanted = ocrDemand?.invoke() ?: true
                val ocrDueAt = if (ocrWanted) OCR_INTERVAL_ACTIVE_MS else OCR_INTERVAL_IDLE_MS
                val ocrDue = currentTime - lastOcrRunAt >= ocrDueAt
                val obstacleDue = currentTime - lastObstacleRunAt >= OBSTACLE_INTERVAL_MS

                when {
                    // Enrollment jumps every queue: a helper is holding the camera on a
                    // face right now and the spoken feedback must feel immediate.
                    faceRecognizer.enrollmentCapture != null || faceDue -> {
                        lastFaceRunAt = currentTime
                        faceRecognizer.process(imageProxy) { sightings ->
                            latestFaces = sightings
                            latestFacesAt = System.currentTimeMillis()
                            if (sightings.isNotEmpty()) onFacesDetected?.invoke(sightings)
                        }
                    }
                    obstacleDue -> {
                        lastObstacleRunAt = currentTime
                        objectDetector.detect(imageProxy) { detections ->
                            val closest = detections.minByOrNull { it.relativeDistance }
                            if (closest != null) latestObstacle = closest
                            // Forward EVERY detection, not just the nearest. Only one object
                            // per frame used to reach the world model, so it could never
                            // see that a path had several things in it — which is exactly
                            // what its aggregated "several objects ahead" line is for.
                            detections.forEach { onObstacleDetected?.invoke(it) }
                        }
                    }
                    ocrDue -> {
                        lastOcrRunAt = currentTime
                        // Keep this frame so an on-demand "read this" can send a real image
                        // to Cloud Vision instead of re-reading a stale on-device string.
                        cacheFrameForCloudOcr(imageProxy)
                        textReader.analyzeImage(imageProxy) { text ->
                            if (text.isNotEmpty()) {
                                latestOcrText = text
                                onTextDetected?.invoke(text)
                            }
                        }
                    }
                    else -> imageProxy.close()
                }
                frameCount++
            }

            // Set up preview use case if PreviewView is provided
            val preview = if (previewView != null) {
                androidx.camera.core.Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
            } else {
                null
            }

            // Default selection: Back facing camera
            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                // Ensure all previous camera bindings are cleared before registering new use cases
                cameraProvider.unbindAll()

                val useCases = mutableListOf<androidx.camera.core.UseCase>(imageAnalysis)
                if (preview != null) {
                    useCases.add(preview)
                }

                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    *useCases.toTypedArray()
                )

                // Claim ownership only after the bind actually succeeded — a failed bind
                // must leave the previous owner's claim intact so it can recover.
                boundGeneration = DrishyaState.claimCameraGeneration()
                boundOwner = lifecycleOwner
                boundPreview = previewView
                // The instance holding the camera is the only one that can produce a
                // frame, and that is not always the service's — while the UI is open its
                // pipeline owns the camera. Claiming the hook on bind means "read this"
                // always reaches whoever can actually answer it.
                DrishyaState.requestOcrFrame = { callback -> requestFrame(callback) }
                if (previewView != null) DrishyaState.uiOwnsCamera = true

                Log.d("VisionManager", "CameraX bound with ${useCases.size} use cases successfully")
            } catch (e: Exception) {
                Log.e("VisionManager", "Failed to bind CameraX use cases to lifecycle: ${e.message}")
            }

        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * Drops this instance's claim without unbinding, so the next owner rebinds cleanly.
     * Used when the viewfinder leaves the screen: the service is about to take the camera
     * back, and it must not be told the preview is still live.
     */
    fun releasePreviewClaim() {
        if (boundPreview != null || pendingPreview != null) {
            DrishyaState.uiOwnsCamera = false
        }
        boundGeneration = -1
        boundOwner = null
        boundPreview = null
        pendingOwner = null
        pendingPreview = null
        bindInFlight = false
    }

    /**
     * Retrieves the latest non-empty recognized text cached from the camera pipeline.
     */
    fun getLatestOcrText(): String {
        return latestOcrText
    }

    /**
     * The most recent frame the OCR lane looked at, for a Cloud Vision read.
     * Returns a copy — the caller may hold it across a network call, and the cached one is
     * replaced from the analyzer thread.
     */
    @Synchronized
    fun latestOcrFrame(): Bitmap? = latestOcrBitmap?.let {
        if (it.isRecycled) null else it.copy(it.config ?: Bitmap.Config.ARGB_8888, false)
    }

    /** True while the cached frame is recent enough to describe what the user faces now. */
    fun hasFreshOcrFrame(): Boolean =
        System.currentTimeMillis() - latestOcrBitmapAt < OCR_FRAME_FRESH_MS

    @Synchronized
    private fun storeOcrFrame(bitmap: Bitmap) {
        latestOcrBitmap?.takeIf { it !== bitmap && !it.isRecycled }?.recycle()
        latestOcrBitmap = bitmap
        latestOcrBitmapAt = System.currentTimeMillis()
    }

    /**
     * Converts the analyzed frame to a Bitmap for later cloud OCR. Deliberately cheap and
     * best-effort: a failure here must never disturb the on-device lane that follows.
     */
    private fun cacheFrameForCloudOcr(imageProxy: ImageProxy) {
        try {
            storeOcrFrame(uprightBitmap(imageProxy))
        } catch (e: Exception) {
            Log.w("VisionManager", "Could not cache OCR frame: ${e.message}")
        }
    }

    /** The frame as a correctly-rotated Bitmap. Does not close the proxy. */
    private fun uprightBitmap(imageProxy: ImageProxy): Bitmap {
        val bitmap = imageProxy.toBitmap()
        val rotation = imageProxy.imageInfo.rotationDegrees
        if (rotation == 0) return bitmap
        val matrix = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            .also { if (it !== bitmap) bitmap.recycle() }
    }

    /**
     * Asks for the next camera frame. The callback runs on the analyzer thread and
     * receives null if the conversion failed. Fires only once.
     */
    fun requestFrame(onFrame: (Bitmap?) -> Unit) {
        frameRequest = onFrame
    }

    /**
     * Retrieves the closest obstacle detected by TFLite.
     */
    /**
     * Every object the detector saw in a frame processed at or after [sinceMs], or null if
     * none has been processed since then (camera not running, or not yet).
     */
    fun getRecentObjects(sinceMs: Long): List<SeenObject>? =
        if (objectDetector.latestSeenAt >= sinceMs) objectDetector.latestSeen else null

    fun getLatestObstacle(): DetectionResult? {
        return latestObstacle
    }

    /** Faces seen within the last few seconds (stale sightings read as "no one there"). */
    fun getLatestFaces(): List<FaceSighting> {
        return if (System.currentTimeMillis() - latestFacesAt < FACES_FRESH_MS) latestFaces
        else emptyList()
    }

    /** Spoken answer for "who is in front?" — built from the freshest face sightings. */
    fun describePeopleAhead(): String {
        val faces = getLatestFaces()
        if (faces.isEmpty()) return "I don't see anyone in front of you."
        // Without an enrolled gallery every face is a stranger by definition — say so
        // plainly instead of implying the person is unrecognizable.
        if (faceRecognizer.enrolledNames().isEmpty()) {
            val n = faces.size
            return if (n == 1) {
                "I can see one person, but I don't know anyone yet. Add people in the Profile tab."
            } else {
                "I can see $n people, but I don't know anyone yet. Add people in the Profile tab."
            }
        }
        val named = faces.mapNotNull { it.name }.distinct()
        val unknownCount = faces.count { it.name == null }
        val parts = mutableListOf<String>()
        if (named.isNotEmpty()) parts.add(named.joinToString(" and "))
        if (unknownCount > 0) {
            parts.add(if (unknownCount == 1) "someone I don't recognize" else "$unknownCount people I don't recognize")
        }
        val nearest = faces.minOf { it.distanceM }
        return "I can see ${parts.joinToString(", and ")}, about %.0f meters ahead.".format(nearest)
    }

    /**
     * Manually updates the obstacle state (used for simulation testing).
     * Triggers the obstacle detection callback to verify warning TTS engine.
     */
    fun setMockObstacle(obstacle: DetectionResult?) {
        latestObstacle = obstacle
        if (obstacle != null) {
            onObstacleDetected?.invoke(obstacle)
        }
    }

    /**
     * Manually updates the OCR recognized text state (used for simulation testing).
     */
    fun setMockOcrText(text: String) {
        latestOcrText = text
    }

    /**
     * Toggles Simulation Mode in the detector.
     */
    fun setSimulationMode(enabled: Boolean) {
        objectDetector.setMockMode(enabled)
    }

    /**
     * Shutdown background executor and interpreter. Must be called in Activity's onDestroy.
     */
    fun destroy() {
        Log.d("VisionManager", "Releasing VisionManager background thread resources")
        objectDetector.destroy()
        faceRecognizer.destroy()
        cameraExecutor.shutdown()
        synchronized(this) {
            latestOcrBitmap?.takeIf { !it.isRecycled }?.recycle()
            latestOcrBitmap = null
        }
    }

    companion object {
        @Volatile
        private var instance: VisionManager? = null

        /**
         * The process's single vision pipeline.
         *
         * The activity and the service both need one, and they used to each build their
         * own — loading TWO YOLO interpreters and TWO MobileFaceNets, roughly 17 MB of
         * duplicated models, on a phone already running the camera and GPS. Only one of
         * them can hold the camera at a time, so the second set was pure waste.
         *
         * Sharing also fixes a correctness bug: face ENROLMENT happens in the UI, but
         * RECOGNITION happens in the service. With separate instances the service kept its
         * own stale in-memory gallery, so someone you had just enrolled might not be
         * recognised until the app was restarted.
         */
        fun get(context: Context): VisionManager =
            instance ?: synchronized(this) {
                instance ?: VisionManager(context.applicationContext).also { instance = it }
            }

        /** A cached OCR frame older than this no longer shows what the user faces. */
        private const val OCR_FRAME_FRESH_MS = 4000L

        /** Face sightings older than this are treated as gone (they walked away). */
        private const val FACES_FRESH_MS = 6000L

        // Lane cadences. Faces run ~3×/second so the recognizer's multi-frame confirmation
        // completes in well under a second — recognition should feel immediate, not
        // eventual. Obstacles stay frequent enough for hazard warning; OCR is the slowest
        // consumer and yields to both unless it is actively needed for relocalization.
        private const val FACE_INTERVAL_MS = 320L
        private const val OBSTACLE_INTERVAL_MS = 600L
        private const val OCR_INTERVAL_ACTIVE_MS = 900L
        private const val OCR_INTERVAL_IDLE_MS = 3000L
    }
}
