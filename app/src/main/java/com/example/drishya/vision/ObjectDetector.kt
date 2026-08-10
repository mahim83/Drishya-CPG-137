package com.example.drishya.vision

import android.content.Context
import android.annotation.SuppressLint
import android.util.Log
import androidx.camera.core.ImageProxy
import com.example.drishya.core.DrishyaState
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions

/**
 * Executes local object detection inference using Google ML Kit.
 * Strictly respects the DrishyaState.isSimulationMode flag to disable background inference during testing.
 */
class ObjectDetector(private val context: Context) {

    // Initialize Google ML Kit Object Detector with STREAM mode for live camera feeds
    private val mlKitDetector = ObjectDetection.getClient(
        ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableClassification() // Enable coarse labeling (Furniture, Fashion, Food, etc.)
            .build()
    )

    init {
        Log.d("ObjectDetector", "ML Kit Object Detector initialized successfully")
    }

    /**
     * Enables or disables mock/simulation mode.
     * Kept as a no-op for backward compatibility.
     */
    fun setMockMode(enabled: Boolean) {
        Log.d("ObjectDetector", "setMockMode call: $enabled (Strict check uses DrishyaState.isSimulationMode)")
    }

    /**
     * Runs inference on the frame image.
     * Note: Must call imageProxy.close() on completion to release the frame.
     */
    @SuppressLint("UnsafeOptInUsageError")
    fun detect(imageProxy: ImageProxy, onDetected: (List<DetectionResult>) -> Unit) {
        // Strict Flag Check: If simulation mode is active, completely bypass real analysis and do not generate mock frames.
        // Simulation data is generated separately from the UI loop.
        if (DrishyaState.isSimulationMode) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        // Create InputImage from ImageProxy frame
        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)

        mlKitDetector.process(inputImage)
            .addOnSuccessListener { detectedObjects ->
                // Clear Bounding Box Handling: Map detected objects to calculate actual distance
                val results = detectedObjects.mapNotNull { obj ->
                    val rawLabel = obj.labels.firstOrNull()?.text ?: return@mapNotNull null
                    val confidence = obj.labels.firstOrNull()?.confidence ?: 0.5f

                    // Map coarse categories to user-friendly names
                    val cleanLabel = when (rawLabel.lowercase()) {
                        "home good" -> "Furniture/Chair"
                        "fashion good" -> "Person/Obstacle"
                        "food" -> "Food/Item"
                        "place" -> "Structure"
                        "plant" -> "Plant/Obstacle"
                        else -> rawLabel
                    }

                    // Estimate distance based on bounding box area ratio
                    val box = obj.boundingBox
                    val imageWidth = inputImage.width
                    val imageHeight = inputImage.height
                    
                    val boxArea = (box.width() * box.height()).toFloat()
                    val frameArea = (imageWidth * imageHeight).toFloat()
                    val areaRatio = if (frameArea > 0f) boxArea / frameArea else 0.05f

                    // Approximate distance in meters
                    val estimatedDistance = (0.3f / (areaRatio + 0.05f)).coerceIn(0.5f, 4.0f)

                    DetectionResult(
                        label = cleanLabel,
                        confidence = confidence,
                        relativeDistance = estimatedDistance,
                        horizontalOffset = if (imageWidth > 0) {
                            ((box.centerX().toFloat() / imageWidth) - 0.5f) * 2f
                        } else 0f
                    )
                }

                // If simulation mode has been turned on while processing, drop results to avoid race triggers
                if (DrishyaState.isSimulationMode) {
                    onDetected(emptyList())
                } else {
                    onDetected(results)
                }
                imageProxy.close()
            }
            .addOnFailureListener { e ->
                Log.e("ObjectDetector", "ML Kit Object Detection failed: ${e.message}")
                onDetected(emptyList())
                imageProxy.close()
            }
    }

    /**
     * Closes the ML Kit detector instance.
     */
    fun destroy() {
        try {
            mlKitDetector.close()
            Log.d("ObjectDetector", "ML Kit Object Detector closed successfully")
        } catch (e: Exception) {
            Log.e("ObjectDetector", "Failed to close ML Kit Detector: ${e.message}")
        }
    }
}

/**
 * Data structure representing a detected obstacle.
 */
data class DetectionResult(
    val label: String,
    val confidence: Float,
    val relativeDistance: Float, // Estimated distance in meters
    /**
     * Where the object sits horizontally in the frame, normalized: -1 = left edge,
     * 0 = dead center, +1 = right edge. The announcer uses it to tell "in the walking
     * path" from "off to the side you're walking past". Defaults to center so mock
     * and simulator detections behave conservatively (treated as in-path).
     */
    val horizontalOffset: Float = 0f
)
