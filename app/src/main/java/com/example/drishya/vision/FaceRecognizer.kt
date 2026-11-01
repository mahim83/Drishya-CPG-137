package com.example.drishya.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.util.Log
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.atan2

/** One face seen in the latest processed frame, already matched against the gallery. */
data class FaceSighting(
    /** Enrolled name, or null when unrecognized. Only set after multi-frame confirmation. */
    val name: String?,
    val similarity: Float,
    /** Rough distance from face size (pinhole model) — good to ~±30%. */
    val distanceM: Float,
    /** True when this face's apparent size grew consistently (person approaching). */
    val approaching: Boolean,
    /**
     * ML Kit's tracking id for this face. A NEW id means a face that just entered view —
     * the announcer uses it to greet someone again when they come back, instead of holding
     * a long silence just because they were seen a minute ago.
     */
    val trackId: Int = -1
)

/**
 * Face recognition lane: ML Kit finds faces, MobileFaceNet turns each aligned crop into a
 * 192-float faceprint, [FaceMatcher] compares against the enrolled gallery. Fully
 * on-device; face crops are discarded immediately after embedding.
 *
 * Accuracy discipline (a wrong name is worse than no name):
 *  - crops are ROTATED so the eyes are level before embedding — MobileFaceNet is trained
 *    on aligned faces and degrades badly on tilted ones;
 *  - faces turned too far away from the camera are skipped rather than guessed at;
 *  - a name is only reported after the SAME identity wins on several frames of one
 *    tracked face, and only when it beats the runner-up by a clear margin.
 */
class FaceRecognizer(private val context: Context) {

    private val TAG = "FaceRecognizer"
    private val scope = CoroutineScope(Dispatchers.IO)

    @Volatile
    private var interpreter: Interpreter? = null

    @Volatile
    private var embeddingSize = 192

    private val store = FaceStore(File(context.filesDir, FaceStore.FILE_NAME))

    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            // Eye landmarks drive alignment — the single biggest accuracy win here.
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.08f)
            .enableTracking() // stable IDs across frames → confirmation + approach
            .build()
    )

    /** Per-tracked-face memory used for confirmation and approach detection. */
    private class Track {
        val heights = ArrayDeque<Float>()
        val names = ArrayDeque<String?>()
    }

    private val tracks = HashMap<Int, Track>()

    /**
     * Set for ONE frame by the enrollment UI. Delivers the faceprints for the next good
     * single-face frame instead of matching it — the real crop AND its mirror image, since
     * a mirrored face is still a valid view of the same person and doubles the chance a
     * later sighting lines up with something enrolled. Empty list = no usable face.
     */
    @Volatile
    var enrollmentCapture: ((List<FloatArray>) -> Unit)? = null

    init {
        scope.launch {
            try {
                val buffer = loadModelFile("mobile_face_net.tflite")
                val itp = Interpreter(buffer, Interpreter.Options().apply { numThreads = 2 })
                embeddingSize = itp.getOutputTensor(0).shape().last()
                interpreter = itp
                Log.i(TAG, "MobileFaceNet loaded (embedding size $embeddingSize)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load mobile_face_net.tflite: ${e.message}")
            }
        }
    }

    private fun loadModelFile(name: String): ByteBuffer {
        val afd = context.assets.openFd(name)
        FileInputStream(afd.fileDescriptor).use { fis ->
            return fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
        }
    }

    /**
     * Processes one camera frame. Converts to an upright bitmap FIRST so the ImageProxy can
     * be closed immediately (no buffer-lifetime races with ML Kit) and so ML Kit's box
     * coordinates line up 1:1 with the bitmap we crop from.
     */
    fun process(imageProxy: ImageProxy, onResult: (List<FaceSighting>) -> Unit) {
        val itp = interpreter
        if (itp == null) {
            imageProxy.close()
            return
        }
        val rotation = imageProxy.imageInfo.rotationDegrees
        val bitmap = try {
            val raw = imageProxy.toBitmap()
            if (rotation != 0) {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                // Rotating allocates a SECOND full-size bitmap; the source has no reader
                // left once it exists. Not freeing it meant every rotated frame — which is
                // every frame on a phone held upright — left one behind.
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    .also { if (it !== raw) raw.recycle() }
            } else raw
        } catch (e: Exception) {
            Log.w(TAG, "Frame conversion failed: ${e.message}")
            // No close here: the finally below runs on the way out of this return and is
            // the single owner of the proxy. Closing in both places double-closed every
            // failed conversion, which CameraX reports as "Image is already closed" from
            // the analyzer thread and which miscounts the ImageReader's free slots.
            return
        } finally {
            imageProxy.close()
        }

        detector.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { faces ->
                scope.launch { handleFaces(bitmap, faces, onResult) }
            }
            .addOnFailureListener { e ->
                Log.w(TAG, "Face detection failed: ${e.message}")
                if (!bitmap.isRecycled) bitmap.recycle()
                onResult(emptyList())
            }
    }

    private fun handleFaces(bitmap: Bitmap, faces: List<Face>, onResult: (List<FaceSighting>) -> Unit) {
        try {
            // ── Enrollment: one clear, close, front-on face ──
            enrollmentCapture?.let { cb ->
                enrollmentCapture = null
                val face = faces.maxByOrNull { it.boundingBox.height() }
                val ratio = face?.let { it.boundingBox.height().toFloat() / bitmap.height } ?: 0f
                val usable = face != null &&
                        faces.size == 1 &&
                        ratio >= MIN_ENROLL_FACE_RATIO &&
                        isFrontOn(face, ENROLL_MAX_YAW_DEG)
                cb(
                    if (usable) {
                        listOfNotNull(embed(bitmap, face), embed(bitmap, face, mirror = true))
                    } else emptyList()
                )
                onResult(emptyList())
                return
            }
            // Nothing below runs during enrollment.

            if (faces.isEmpty()) {
                tracks.clear()
                onResult(emptyList())
                return
            }

            val gallery = store.loadIfChanged()
            val seenIds = HashSet<Int>()
            val sightings = faces
                .sortedByDescending { it.boundingBox.height() }
                .take(MAX_FACES_PER_FRAME)
                .mapNotNull { face ->
                    val ratio = face.boundingBox.height().toFloat() / bitmap.height
                    if (ratio < MIN_MATCH_FACE_RATIO) return@mapNotNull null

                    val trackId = face.trackingId ?: NO_TRACK_ID
                    seenIds.add(trackId)
                    val track = tracks.getOrPut(trackId) { Track() }

                    track.heights.addLast(ratio)
                    while (track.heights.size > TRACK_HISTORY) track.heights.removeFirst()

                    // Identify only on faces turned reasonably toward us; a steep profile
                    // produces a garbage faceprint that can match the wrong person.
                    val frameName = if (gallery.isEmpty() || !isFrontOn(face, MATCH_MAX_YAW_DEG)) {
                        null
                    } else {
                        embed(bitmap, face)?.let { FaceMatcher.bestMatch(it, gallery) }?.name
                    }
                    track.names.addLast(frameName)
                    while (track.names.size > NAME_HISTORY) track.names.removeFirst()

                    FaceSighting(
                        name = confirmedName(track),
                        similarity = 0f,
                        distanceM = (FACE_DISTANCE_K / ratio).coerceIn(0.3f, 6.0f),
                        approaching = isApproaching(track),
                        trackId = trackId
                    )
                }
            tracks.keys.retainAll(seenIds) // forget faces that left the frame
            onResult(sightings)
        } catch (e: Exception) {
            Log.e(TAG, "Face handling failed: ${e.message}")
            onResult(emptyList())
        } finally {
            // handleFaces has several early returns (enrollment, no faces, failure) and
            // this lane runs for the whole life of the service. The frame is ours and
            // nothing downstream keeps it — embeddings are plain float arrays — so it is
            // released here rather than on all five paths individually.
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /**
     * A name is reported only when it won on at least [MIN_NAME_AGREEMENT] of the recent
     * frames for this tracked face. One lucky frame is never enough — that is what made
     * early field tests announce the wrong person.
     */
    private fun confirmedName(track: Track): String? {
        if (track.names.size < MIN_NAME_AGREEMENT) return null
        val counts = track.names.filterNotNull().groupingBy { it }.eachCount()
        val (name, hits) = counts.maxByOrNull { it.value } ?: return null
        return if (hits >= MIN_NAME_AGREEMENT) name else null
    }

    /**
     * Approaching = the face is consistently growing. Compares the average of the newest
     * samples against the oldest ones, so a single jittery box can't trigger it.
     */
    private fun isApproaching(track: Track): Boolean {
        if (track.heights.size < 4) return false
        val list = track.heights.toList()
        val oldest = list.take(2).average().toFloat()
        val newest = list.takeLast(2).average().toFloat()
        return oldest > 0f && newest > oldest * APPROACH_GROWTH
    }

    /** Rejects faces turned/tilted too far to embed reliably. */
    private fun isFrontOn(face: Face, maxYawDeg: Float): Boolean =
        abs(face.headEulerAngleY) <= maxYawDeg && abs(face.headEulerAngleX) <= MAX_PITCH_DEG

    /**
     * Aligned crop → MobileFaceNet. The region around the face is rotated so the eye line
     * is horizontal, then centre-cropped and scaled to 112×112.
     */
    private fun embed(bitmap: Bitmap, face: Face, mirror: Boolean = false): FloatArray? {
        val itp = interpreter ?: return null
        return try {
            val box = face.boundingBox
            // Work on a generous square around the face so rotation can't pull in blank
            // corners where the cheeks should be.
            val cx = box.exactCenterX()
            val cy = box.exactCenterY()
            val half = maxOf(box.width(), box.height()) * 0.75f
            val region = Rect(
                (cx - half).toInt().coerceAtLeast(0),
                (cy - half).toInt().coerceAtLeast(0),
                (cx + half).toInt().coerceAtMost(bitmap.width),
                (cy + half).toInt().coerceAtMost(bitmap.height)
            )
            if (region.width() < 40 || region.height() < 40) return null

            var crop = Bitmap.createBitmap(bitmap, region.left, region.top, region.width(), region.height())

            // Roll correction from the eye landmarks (fall back to ML Kit's roll angle).
            val leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
            val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
            val rollDeg = if (leftEye != null && rightEye != null) {
                Math.toDegrees(
                    atan2((rightEye.y - leftEye.y).toDouble(), (rightEye.x - leftEye.x).toDouble())
                ).toFloat()
            } else {
                -face.headEulerAngleZ
            }
            if (abs(rollDeg) > 3f) {
                val m = Matrix().apply { postRotate(-rollDeg, crop.width / 2f, crop.height / 2f) }
                // NOTE: rotation grows the bitmap to the rotated bounding box, so the crop
                // below must be sized from the FACE, not from crop.width — otherwise the
                // zoom level drifts with head tilt and embeddings of the same person stop
                // matching each other.
                crop = Bitmap.createBitmap(crop, 0, 0, crop.width, crop.height, m, true)
            }

            // Centre-crop to a fixed multiple of the detected face size, measured in the
            // ORIGINAL bitmap's pixels, so every faceprint sees the same framing.
            val faceSize = maxOf(box.width(), box.height())
            val targetHalf = (faceSize * FACE_CROP_SCALE / 2f).toInt()
            val cxCrop = crop.width / 2
            val cyCrop = crop.height / 2
            val l = (cxCrop - targetHalf).coerceAtLeast(0)
            val t = (cyCrop - targetHalf).coerceAtLeast(0)
            val r = (cxCrop + targetHalf).coerceAtMost(crop.width)
            val b = (cyCrop + targetHalf).coerceAtMost(crop.height)
            if (r - l > 32 && b - t > 32) {
                crop = Bitmap.createBitmap(crop, l, t, r - l, b - t)
            }

            if (mirror) {
                val m = Matrix().apply { preScale(-1f, 1f) }
                crop = Bitmap.createBitmap(crop, 0, 0, crop.width, crop.height, m, true)
            }

            val input = Bitmap.createScaledBitmap(crop, INPUT_SIZE, INPUT_SIZE, true)
            val buffer = ByteBuffer.allocateDirect(4 * INPUT_SIZE * INPUT_SIZE * 3)
                .order(ByteOrder.nativeOrder())
            val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
            input.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            for (p in pixels) {
                // MobileFaceNet normalization: (x - 127.5) / 128
                buffer.putFloat(((p shr 16 and 0xFF) - 127.5f) / 128f)
                buffer.putFloat(((p shr 8 and 0xFF) - 127.5f) / 128f)
                buffer.putFloat(((p and 0xFF) - 127.5f) / 128f)
            }

            val output = Array(1) { FloatArray(embeddingSize) }
            itp.run(buffer, output)
            output[0]
        } catch (e: Exception) {
            Log.w(TAG, "Embedding failed: ${e.message}")
            null
        }
    }

    // Gallery passthroughs for the enrollment UI.
    fun enrolledNames(): List<String> = store.listNames()
    fun addPerson(name: String, embeddings: List<FloatArray>) = store.addPerson(name, embeddings)
    fun removePerson(name: String): Boolean = store.removePerson(name)

    fun destroy() {
        detector.close()
        interpreter?.close()
        interpreter = null
        scope.cancel()
    }

    companion object {
        private const val INPUT_SIZE = 112
        private const val MAX_FACES_PER_FRAME = 3
        private const val TRACK_HISTORY = 6
        private const val NAME_HISTORY = 4
        private const val NO_TRACK_ID = -1

        /** Frames of one tracked face that must agree before a name is spoken. */
        private const val MIN_NAME_AGREEMENT = 2

        /** Face must fill ≥10% of frame height to attempt matching (≈ within ~2 m).
         * Smaller faces carry too little detail and were the main source of wrong names. */
        private const val MIN_MATCH_FACE_RATIO = 0.10f

        /** Enrollment needs a big, close face (≈ within 1 m) for a clean faceprint. */
        private const val MIN_ENROLL_FACE_RATIO = 0.15f

        /** Max head turn (degrees) for matching / for enrollment. */
        private const val MATCH_MAX_YAW_DEG = 35f
        private const val ENROLL_MAX_YAW_DEG = 25f
        private const val MAX_PITCH_DEG = 30f

        /** Crop width as a multiple of the detected face box — fixed so every faceprint,
         * enrolled or live, sees the same framing regardless of head tilt. */
        private const val FACE_CROP_SCALE = 1.25f

        /** Pinhole constant: face height ≈ 0.19 of frame at 1 m for a typical phone FOV. */
        private const val FACE_DISTANCE_K = 0.19f

        /** Newest samples ≥115% of oldest ⇒ approaching. */
        private const val APPROACH_GROWTH = 1.15f
    }
}
