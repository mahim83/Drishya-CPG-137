package com.example.drishya.vision

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.camera.core.ImageProxy
import com.example.drishya.core.DrishyaState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * YOLOv8 obstacle detector, self-configuring against whatever TFLite export is shipped
 * in assets: it reads the interpreter's tensor metadata for input size, float vs
 * quantized I/O, and output layout ([1, attrs, boxes] vs [1, boxes, attrs]) instead of
 * assuming one export variant — a wrong assumption here fails silently (zero detections),
 * which is exactly how the original hardcoded version died.
 *
 * Ships the stock COCO yolov8n (80 classes at 640 px). A 14-class custom export was tried
 * and removed: it dropped bed, toilet, refrigerator, tv, dog, bench and potted plant —
 * furniture a blind user walks into indoors — kept two dead classes (giraffe, hot dog), and
 * ran at half the input resolution, which is where small and distant objects are lost. It
 * was a net downgrade in everything except speed.
 *
 * Accuracy here rests on three things beyond the weights themselves:
 *  - LETTERBOXED input, so objects keep the proportions the model was trained on;
 *  - real per-class NMS, so several distinct obstacles survive instead of one per label;
 *  - distance from a pinhole model with per-class height priors (a person filling half the
 *    frame is ~2 m away; a chair the same size is much closer).
 */
class YoloObjectDetector(private val context: Context) {

    private val TAG = "YoloObjectDetector"

    @Volatile
    private var interpreter: Interpreter? = null
    private val scope = CoroutineScope(Dispatchers.IO)

    // Resolved from the model at load time.
    private var inputSize = 640
    private var inputChannelsFirst = false // NCHW input layout (see loadCandidate)
    private var inputIsFloat = true
    private var inputScale = 1f
    private var inputZeroPoint = 0
    private var outputAttrsFirst = true // [1, attrs, boxes] when true
    private var numAttrs = 84
    private var numBoxes = 8400
    private var outputIsFloat = true
    private var outputScale = 1f
    private var outputZeroPoint = 0

    // ── Signed vs unsigned quantization ──
    // TFLite has TWO 8-bit types and they are not interchangeable. A UINT8 tensor stores
    // 0..255, but ByteBuffer.get() hands back a SIGNED Kotlin Byte, so every value from 128
    // up sign-extends to a negative number: a class score of 200 reads as -56 and the box
    // is discarded. Treating "not float32" as one case therefore produced near-zero
    // detections on a uint8 export while logging a cheerful "quant" — the exact silent
    // failure this class was rewritten to stop assuming its way into.
    private var inputIsUnsigned = false
    private var outputIsUnsigned = false
    private var labels: List<String> = emptyList()

    /**
     * Serializes every touch of [interpreter] and the shape fields decoded alongside it.
     *
     * ── Why this is not optional ──
     *
     * A TFLite Interpreter is NOT thread-safe, and [scope] is Dispatchers.IO — a thread
     * POOL. Model init and each frame's inference were both launched into it with nothing
     * holding them apart, so two inferences whose timing overlapped ran `itp.run()` on the
     * same interpreter concurrently. Device logs showed the result: repeated
     * `Fatal signal 6 (SIGABRT)` inside libtensorflowlite_jni's NativeInterpreterWrapper_run,
     * on threads named DefaultDispatch.
     *
     * The crashes were the loud half. The quiet half is worse: when two runs interleave
     * without aborting, the output buffer is read while being written, so the per-class
     * scores are torn garbage and the arg-max lands wherever. That is what surfaced as
     * the detector "telling everything as person" — person is class index 0, the first
     * thing a scan of a corrupted score row settles on.
     *
     * The camera lane only asks for a detection every 600 ms and inference averages
     * ~113 ms, which is why this stayed rare enough to look intermittent rather than
     * broken: it needed a frame to land while a slow one (thermal throttling, memory
     * pressure) was still running.
     */
    private val interpreterMutex = kotlinx.coroutines.sync.Mutex()

    init {
        // Held across init so a frame arriving mid-load cannot read half-written shape
        // fields — numAttrs/numBoxes/outputAttrsFirst are decoded here and read there.
        scope.launch { interpreterMutex.withLock { initTFLiteModel() } }
    }

    private fun initTFLiteModel() {
        for ((modelAsset, labelsAsset) in MODEL_CANDIDATES) {
            try {
                loadCandidate(modelAsset, labelsAsset)
                return
            } catch (e: Exception) {
                Log.e(TAG, "Could not load $modelAsset (${e.message}) — trying next candidate")
            }
        }
        Log.e(TAG, "No YOLO model could be loaded — obstacle detection is unavailable")
    }

    private fun loadCandidate(modelAsset: String, labelsAsset: String) {
        // Labels must match the model's training class order (dataset.yaml `names`),
        // so each model candidate carries its own labels file.
        labels = context.assets.open(labelsAsset).bufferedReader().readLines()
            .map { it.trim() }.filter { it.isNotEmpty() }

        val modelBuffer = loadModelFile(modelAsset)
        val itp = Interpreter(modelBuffer, Interpreter.Options().apply { numThreads = 4 })

        val inputTensor = itp.getInputTensor(0)
        // [1, H, W, 3] (NHWC, standard TFLite) or [1, 3, H, W] (NCHW — ONNX-routed
        // exports keep PyTorch's channels-first layout; best.tflite is one of these).
        val inShape = inputTensor.shape()
        inputChannelsFirst = inShape.size == 4 && inShape[1] == 3 && inShape[3] != 3
        inputSize = if (inputChannelsFirst) inShape[2] else inShape[1]
        inputIsFloat = inputTensor.dataType() == DataType.FLOAT32
        if (!inputIsFloat) {
            inputIsUnsigned = inputTensor.dataType() == DataType.UINT8
            inputScale = inputTensor.quantizationParams().scale
            inputZeroPoint = inputTensor.quantizationParams().zeroPoint
        }

        val outputTensor = itp.getOutputTensor(0)
        val outShape = outputTensor.shape() // [1, 84, 8400] or [1, 8400, 84]
        outputAttrsFirst = outShape[1] < outShape[2]
        numAttrs = if (outputAttrsFirst) outShape[1] else outShape[2]
        numBoxes = if (outputAttrsFirst) outShape[2] else outShape[1]
        outputIsFloat = outputTensor.dataType() == DataType.FLOAT32
        if (!outputIsFloat) {
            outputIsUnsigned = outputTensor.dataType() == DataType.UINT8
            outputScale = outputTensor.quantizationParams().scale
            outputZeroPoint = outputTensor.quantizationParams().zeroPoint
        }

        // A model whose class count disagrees with its labels file would announce the
        // WRONG names — worse than no detection. Fail this candidate loudly instead.
        val classCount = numAttrs - 4
        require(labels.isEmpty() || labels.size == classCount) {
            "$labelsAsset has ${labels.size} labels but $modelAsset outputs $classCount classes"
        }

        interpreter = itp
        Log.i(
            TAG,
            "YOLO ready [$modelAsset]: input ${inputSize}px " +
                    "${if (inputChannelsFirst) "NCHW" else "NHWC"} ${if (inputIsFloat) "float32" else "quant"}, " +
                    "output ${outShape.joinToString("x")} ${if (outputIsFloat) "float32" else "quant"}, " +
                    "${labels.size} labels"
        )
    }

    private fun loadModelFile(modelName: String): MappedByteBuffer {
        val assetFileDescriptor = context.assets.openFd(modelName)
        val fileInputStream = FileInputStream(assetFileDescriptor.fileDescriptor)
        val fileChannel = fileInputStream.channel
        return fileChannel.map(
            FileChannel.MapMode.READ_ONLY,
            assetFileDescriptor.startOffset,
            assetFileDescriptor.declaredLength
        )
    }

    fun setMockMode(enabled: Boolean) {
        Log.d(TAG, "Mock mode: $enabled")
    }

    fun detect(imageProxy: ImageProxy, onDetected: (List<DetectionResult>) -> Unit) {
        if (DrishyaState.isSimulationMode || interpreter == null) {
            imageProxy.close()
            return
        }

        // ── The frame must be turned upright before the model sees it ──
        //
        // ImageProxy.toBitmap() hands back the SENSOR's orientation, and on a phone held
        // normally the sensor is mounted 90° round — so this fed the detector a scene
        // lying on its side. FaceRecognizer and VisionManager.uprightBitmap both already
        // correct for imageInfo.rotationDegrees; this lane was the one that did not.
        //
        // It degrades detection rather than breaking it, which is why it survived: the
        // model still fires on whatever it can make out, at confidences hovering just
        // over the 0.45 threshold, and picks classes that match the SIDEWAYS shape. A
        // standing bottle rotated 90° is a long horizontal object, so it came back as
        // "bed", "keyboard" or "chair" — every one of them long and horizontal — while
        // the upright bottle itself was never reported at all.
        val rotation = imageProxy.imageInfo.rotationDegrees
        val raw = imageProxy.toBitmap()
        imageProxy.close() // Close early to free CameraX buffer
        val bitmap = if (rotation == 0) raw else {
            val matrix = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                .also { if (it !== raw) raw.recycle() }
        }

        scope.launch {
            try {
                // tryLock, not withLock: if an inference is still running, this frame is
                // already stale and QUEUEING it would only guarantee acting on old data
                // once the backlog cleared. Dropping it is the same bargain CameraX makes
                // upstream with STRATEGY_KEEP_ONLY_LATEST — always work on the newest
                // frame, never on a queue of them.
                if (!interpreterMutex.tryLock()) {
                    onDetected(emptyList())
                    return@launch
                }
                val results = try {
                    runInference(bitmap)
                } finally {
                    interpreterMutex.unlock()
                }
                if (!DrishyaState.isSimulationMode) {
                    onDetected(results)
                } else {
                    onDetected(emptyList())
                }
            } catch (e: Exception) {
                Log.e(TAG, "Inference failed: ${e.message}")
                onDetected(emptyList())
            } finally {
                // This lane runs for the whole life of the service, several frames a
                // second. Leaving each full-resolution frame for the collector to find
                // is avoidable heap churn on exactly the device class that can least
                // afford it; the letterboxed copy inference works on is already freed.
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    /** Every object (any class) from the most recent frame, and when that frame ran. */
    @Volatile
    var latestSeen: List<SeenObject> = emptyList()
        private set

    @Volatile
    var latestSeenAt: Long = 0L
        private set

    // Rolling latency stats, logged periodically — the ground truth for comparing
    // model candidates' real on-device cost (export dtype matters more than file size).
    private var inferenceCount = 0L
    private var inferenceTotalMs = 0L

    private fun runInference(bitmap: Bitmap): List<DetectionResult> {
        val itp = interpreter ?: return emptyList()

        // LETTERBOX, never stretch. YOLO is trained on aspect-preserved input; squeezing a
        // 4:3 camera frame into a square distorts every object away from the shapes the
        // model learned — people become squat, poles become wide — and costs real recall.
        // The scale and padding are kept so boxes can be mapped back to the true frame,
        // which the distance estimate depends on.
        val scale = minOf(inputSize.toFloat() / bitmap.width, inputSize.toFloat() / bitmap.height)
        val scaledW = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val scaledH = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val padX = (inputSize - scaledW) / 2f
        val padY = (inputSize - scaledH) / 2f

        val letterboxed = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        val resized = Bitmap.createScaledBitmap(bitmap, scaledW, scaledH, true)
        android.graphics.Canvas(letterboxed).apply {
            // Grey is what Ultralytics pads with; black would read as dark objects.
            drawColor(android.graphics.Color.rgb(114, 114, 114))
            drawBitmap(resized, padX, padY, null)
        }
        if (resized !== bitmap) resized.recycle()

        val input = buildInputBuffer(letterboxed)
        letterboxed.recycle()

        // Fraction of the padded square actually occupied by the frame, so a box height
        // can be converted back to a fraction of the REAL frame.
        val contentHeightRatio = scaledH.toFloat() / inputSize
        val contentWidthRatio = scaledW.toFloat() / inputSize
        val padXRatio = padX / inputSize
        val padYRatio = padY / inputSize

        val bytesPerOut = if (outputIsFloat) 4 else 1
        val output = ByteBuffer.allocateDirect(numAttrs * numBoxes * bytesPerOut)
            .order(ByteOrder.nativeOrder())
        val startedAt = android.os.SystemClock.elapsedRealtime()
        itp.run(input, output)
        inferenceTotalMs += android.os.SystemClock.elapsedRealtime() - startedAt
        if (++inferenceCount % LATENCY_LOG_EVERY == 0L) {
            Log.i(TAG, "Inference avg %.0f ms over $inferenceCount runs".format(
                inferenceTotalMs.toFloat() / inferenceCount))
        }

        val detections = mutableListOf<Candidate>()
        for (box in 0 until numBoxes) {
            var maxScore = -1f
            var classIndex = -1
            for (attr in 4 until numAttrs) {
                val score = outputValue(output, attr, box)
                if (score > maxScore) {
                    maxScore = score
                    classIndex = attr - 4
                }
            }
            if (maxScore < CONFIDENCE_THRESHOLD) continue

            val label = labels.getOrNull(classIndex) ?: "object"
            // Diagnostic: every class the MODEL is confident about, logged before the
            // hazard gate drops the ones with no height. Without this there is no way to
            // tell "the model never saw it" from "it was seen and then filtered", which
            // are opposite problems with opposite fixes.
            if (DETECTION_DEBUG) {
                Log.d(TAG, "raw detection: %s %.2f (hazard=%b)"
                    .format(label, maxScore, HAZARD_HEIGHTS.containsKey(label)))
            }
            // Every class is kept for "what objects are in front of me"; only hazard
            // classes (those with a real-world height) can be RANGED and warned about.
            val realHeight = HAZARD_HEIGHTS[label]

            var h = outputValue(output, 3, box)
            if (h > 2f) h /= inputSize // pixel-coordinate exports → normalize
            if (h <= 0.01f) continue

            var cx = outputValue(output, 0, box)
            if (cx > 2f) cx /= inputSize
            var cy = outputValue(output, 1, box)
            if (cy > 2f) cy /= inputSize
            var w = outputValue(output, 2, box)
            if (w > 2f) w /= inputSize

            // Undo the letterbox: strip the padding and rescale, so the height used below
            // is a fraction of the ACTUAL frame rather than of a padded square.
            val trueH = h / contentHeightRatio
            val trueW = w / contentWidthRatio
            val trueCx = ((cx - padXRatio) / contentWidthRatio).coerceIn(0f, 1f)
            val trueCy = ((cy - padYRatio) / contentHeightRatio).coerceIn(0f, 1f)
            if (trueH <= 0.01f) continue

            // Pinhole: distance = realHeight / (2·tan(vFOV/2) · heightRatio), vFOV ≈ 65°.
            val distance = if (realHeight != null) {
                (realHeight / (1.27f * trueH)).coerceIn(0.3f, 8.0f)
            } else {
                UNRANGED
            }
            detections.add(
                Candidate(label, maxScore, distance, trueCx, trueCy, trueW, trueH)
            )
        }

        // Everything the model is confident about, any class, for the on-device answer to
        // "what objects are in front of me". Read by VisionManager.getRecentObjects.
        latestSeen = nonMaxSuppression(detections, MAX_SEEN).map {
            SeenObject(
                label = it.label,
                confidence = it.confidence,
                horizontalOffset = ((it.cx - 0.5f) * 2f).coerceIn(-1f, 1f),
                distanceM = it.distance.takeIf { d -> d != UNRANGED }
            )
        }
        latestSeenAt = System.currentTimeMillis()

        // Hazards only, exactly as before: NMS is per class, so filtering first changes nothing.
        return nonMaxSuppression(detections.filter { it.distance != UNRANGED }, MAX_DETECTIONS).map {
            DetectionResult(
                label = it.label,
                confidence = it.confidence,
                relativeDistance = it.distance,
                horizontalOffset = ((it.cx - 0.5f) * 2f).coerceIn(-1f, 1f)
            )
        }
    }

    /** One surviving box before suppression, with the geometry NMS needs. */
    private data class Candidate(
        val label: String,
        val confidence: Float,
        val distance: Float,
        val cx: Float,
        val cy: Float,
        val w: Float,
        val h: Float
    )

    /**
     * Real per-class non-maximum suppression.
     *
     * This replaces "keep the nearest box per label", which cost two things: a row of
     * chairs or a group of people collapsed into a single object, and a spurious box that
     * happened to estimate closer than the true one silently won. Proper NMS keeps the most
     * CONFIDENT box and discards only genuine duplicates of it, so distinct obstacles
     * survive and the winner is the one the model actually believes in.
     */
    private fun nonMaxSuppression(candidates: List<Candidate>, limit: Int): List<Candidate> {
        val kept = ArrayList<Candidate>()
        for ((_, group) in candidates.groupBy { it.label }) {
            val survivors = ArrayList<Candidate>()
            for (candidate in group.sortedByDescending { it.confidence }) {
                if (survivors.none { iou(it, candidate) > NMS_IOU_THRESHOLD }) {
                    survivors.add(candidate)
                }
                if (survivors.size >= MAX_PER_CLASS) break
            }
            kept.addAll(survivors)
        }
        // Nearest first: the announcer only ever cares about the closest few.
        return kept.sortedBy { it.distance }.take(limit)
    }

    /** Intersection over union of two centre/size boxes. */
    private fun iou(a: Candidate, b: Candidate): Float {
        val interW = (minOf(a.cx + a.w / 2f, b.cx + b.w / 2f) -
            maxOf(a.cx - a.w / 2f, b.cx - b.w / 2f)).coerceAtLeast(0f)
        val interH = (minOf(a.cy + a.h / 2f, b.cy + b.h / 2f) -
            maxOf(a.cy - a.h / 2f, b.cy - b.h / 2f)).coerceAtLeast(0f)
        val intersection = interW * interH
        val union = a.w * a.h + b.w * b.h - intersection
        return if (union <= 0f) 0f else intersection / union
    }

    private fun buildInputBuffer(bitmap: Bitmap): ByteBuffer {
        val pixels = IntArray(inputSize * inputSize)
        bitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        val bytesPerVal = if (inputIsFloat) 4 else 1
        val buf = ByteBuffer.allocateDirect(bytesPerVal * inputSize * inputSize * 3)
            .order(ByteOrder.nativeOrder())

        fun putChannelValue(raw: Int) {
            val v = raw / 255.0f
            if (inputIsFloat) buf.putFloat(v) else buf.put(quantize(v))
        }

        if (inputChannelsFirst) {
            // NCHW: full R plane, then G plane, then B plane.
            for (shift in intArrayOf(16, 8, 0)) {
                for (p in pixels) putChannelValue(p shr shift and 0xFF)
            }
        } else {
            // NHWC: RGB interleaved per pixel.
            for (p in pixels) {
                putChannelValue(p shr 16 and 0xFF)
                putChannelValue(p shr 8 and 0xFF)
                putChannelValue(p and 0xFF)
            }
        }
        return buf
    }

    /**
     * Clamped to the range the tensor's OWN type can hold. The old single range of
     * -128..255 belonged to neither type: it let an int8 tensor receive 200, which wraps
     * to -56 and feeds the model a dark pixel where a bright one was meant.
     */
    private fun quantize(value: Float): Byte {
        val q = ((value / inputScale) + inputZeroPoint).toInt()
        return if (inputIsUnsigned) q.coerceIn(0, 255).toByte() else q.coerceIn(-128, 127).toByte()
    }

    /** Layout- and dtype-aware read of output[attr][box]. */
    private fun outputValue(output: ByteBuffer, attr: Int, box: Int): Float {
        val index = if (outputAttrsFirst) attr * numBoxes + box else box * numAttrs + attr
        return if (outputIsFloat) {
            output.getFloat(index * 4)
        } else {
            val raw = output.get(index).toInt()
            val stored = if (outputIsUnsigned) raw and 0xFF else raw
            (stored - outputZeroPoint) * outputScale
        }
    }

    fun destroy() {
        interpreter?.close()
        interpreter = null
        scope.cancel()
    }

    companion object {
        /** Logs every above-threshold class before the hazard gate. Diagnostic only. */
        private const val DETECTION_DEBUG = true

        private const val CONFIDENCE_THRESHOLD = 0.45f

        /** Distance placeholder for classes with no height prior: seen, but not ranged. */
        private const val UNRANGED = Float.MAX_VALUE

        /** Cap on the all-class list kept for "what objects are in front of me". */
        private const val MAX_SEEN = 12

        /** Boxes overlapping more than this are the same object detected twice. */
        private const val NMS_IOU_THRESHOLD = 0.45f

        /** A crowd is still a crowd; past a few instances the extras add nothing. */
        private const val MAX_PER_CLASS = 4
        private const val MAX_DETECTIONS = 10

        /** How often the rolling average inference latency is written to the log. */
        private const val LATENCY_LOG_EVERY = 25L

        /**
         * Models tried in order at startup; the first that loads (and whose labels file
         * agrees with its class count) wins. best.tflite is the custom-trained 14-class
         * model; stock COCO yolov8n stays as the safety net.
         */
        private val MODEL_CANDIDATES = listOf(
            "yolov8n.tflite" to "coco_labels.txt"
        )

        /**
         * Detected classes treated as walking hazards, with typical real-world heights
         * (m) for pinhole distance estimation. Anything not listed is ignored —
         * announcing every cup and book in view would be noise, not assistance.
         * Covers the union of both models' vocabularies; unused keys are harmless.
         * (The custom model's 'giraffe' and 'hot dog' are dataset artifacts, left out
         * deliberately so they can never be announced as obstacles.)
         */
        // cat, dog, refrigerator, umbrella: muted on request, by removal from this map —
        // it is the SAME gate the detection loop uses to decide whether something becomes
        // a hazard at all (see the lookup a few lines above this class), so a removed
        // entry disappears from both the spoken alert and the on-screen obstacle chip.
        // That is deliberate, not a shortcut: this app's user cannot see the chip, so a
        // class silenced from speech but still tracked visually would not be muted for
        // them at all. Add or remove entries here to change what is muted.
        private val HAZARD_HEIGHTS = mapOf(
            "person" to 1.65f,
            "bicycle" to 1.0f,
            "car" to 1.5f,
            "motorcycle" to 1.1f,
            "bus" to 3.0f,
            "truck" to 3.0f,
            "bench" to 0.85f,
            "backpack" to 0.5f,
            "suitcase" to 0.6f,
            "chair" to 0.85f,
            "couch" to 0.85f,
            "potted plant" to 0.6f,
            "bed" to 0.6f,
            "dining table" to 0.75f,
            "toilet" to 0.75f,
            "tv" to 0.6f,
            "bottle" to 0.25f,
            "stop sign" to 0.75f,

            // ── Classroom / desk objects ──
            //
            // Chosen for HEIGHT as much as for relevance: distance here is derived from an
            // object's real height against the fraction of frame height its box covers, so
            // a flat object gives a tiny pixel height and a wildly wrong distance. That
            // rules out the rest of the classroom vocabulary the model knows — keyboard
            // (~3 cm), mouse (~4 cm), remote, scissors and cell phone are all detected
            // perfectly well but cannot be RANGED, and announcing a confident-sounding
            // distance that is off by metres is worse than saying nothing.
            "laptop" to 0.25f,      // open screen
            "book" to 0.22f,        // upright on a shelf or desk
            "handbag" to 0.30f,     // the floor-clutter group, with backpack/suitcase
            "cup" to 0.12f,         // marginal height, but knocking one over matters
            "clock" to 0.30f,       // wall landmark
            "sink" to 0.90f,        // labs and practical rooms; rim height

            // ── Flat desk peripherals: APPARENT extent, not physical thickness ──
            //
            // Distance here is realHeight / (1.27 · boxHeightFraction), so the value must
            // match what the bounding box actually spans in the image — and for something
            // lying flat, seen from a standing or sitting angle, that is its DEPTH
            // foreshortened, never its thickness. A keyboard is ~3 cm thick; feeding 0.03
            // makes a keyboard filling 12% of frame height compute as 0.2 m, which the
            // 0.3 m clamp then reports as "right in front of you" — a false collision
            // warning for something sitting harmlessly on a desk.
            //
            // These figures put a keyboard/mouse at arm's length at roughly 0.9 m, which
            // is about right. Distances for them stay coarser than for upright objects:
            // the box height varies with viewing angle far more than a chair's does.
            "keyboard" to 0.14f,
            "mouse" to 0.07f
        )
    }
}
