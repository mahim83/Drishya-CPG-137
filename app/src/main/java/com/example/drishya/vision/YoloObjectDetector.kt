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
    private var labels: List<String> = emptyList()

    init {
        scope.launch { initTFLiteModel() }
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

        val bitmap = imageProxy.toBitmap()
        imageProxy.close() // Close early to free CameraX buffer

        scope.launch {
            try {
                val results = runInference(bitmap)
                if (!DrishyaState.isSimulationMode) {
                    onDetected(results)
                } else {
                    onDetected(emptyList())
                }
            } catch (e: Exception) {
                Log.e(TAG, "Inference failed: ${e.message}")
                onDetected(emptyList())
            }
        }
    }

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
            val realHeight = HAZARD_HEIGHTS[label] ?: continue // not a hazard class → skip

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
            val distance = (realHeight / (1.27f * trueH)).coerceIn(0.3f, 8.0f)
            detections.add(
                Candidate(label, maxScore, distance, trueCx, trueCy, trueW, trueH)
            )
        }

        return nonMaxSuppression(detections).map {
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
    private fun nonMaxSuppression(candidates: List<Candidate>): List<Candidate> {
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
        return kept.sortedBy { it.distance }.take(MAX_DETECTIONS)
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

    private fun quantize(value: Float): Byte =
        ((value / inputScale) + inputZeroPoint).toInt().coerceIn(-128, 255).toByte()

    /** Layout- and dtype-aware read of output[attr][box]. */
    private fun outputValue(output: ByteBuffer, attr: Int, box: Int): Float {
        val index = if (outputAttrsFirst) attr * numBoxes + box else box * numAttrs + attr
        return if (outputIsFloat) {
            output.getFloat(index * 4)
        } else {
            (output.get(index).toInt() - outputZeroPoint) * outputScale
        }
    }

    fun destroy() {
        interpreter?.close()
        interpreter = null
        scope.cancel()
    }

    companion object {
        private const val CONFIDENCE_THRESHOLD = 0.45f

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
        private val HAZARD_HEIGHTS = mapOf(
            "person" to 1.65f,
            "bicycle" to 1.0f,
            "car" to 1.5f,
            "motorcycle" to 1.1f,
            "bus" to 3.0f,
            "truck" to 3.0f,
            "bench" to 0.85f,
            "cat" to 0.3f,
            "dog" to 0.5f,
            "backpack" to 0.5f,
            "suitcase" to 0.6f,
            "chair" to 0.85f,
            "couch" to 0.85f,
            "potted plant" to 0.6f,
            "bed" to 0.6f,
            "dining table" to 0.75f,
            "toilet" to 0.75f,
            "tv" to 0.6f,
            "refrigerator" to 1.7f,
            // Custom-model classes not in the stock hazard set:
            "bottle" to 0.25f,
            "umbrella" to 0.85f,
            "stop sign" to 0.75f
        )
    }
}
