package com.example.drishya.vision

import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * Handles image processing frame-by-frame using Google ML Kit to recognize text components.
 */
class TextReader {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    /**
     * Extracts text from the CameraX frame.
     * Note: Must call imageProxy.close() on completion to release the frame.
     */
    @OptIn(ExperimentalGetImage::class)
    fun analyzeImage(imageProxy: ImageProxy, onTextFound: (String) -> Unit) {
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        // Convert the media image frame to ML Kit InputImage format
        val imageInput = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)

        recognizer.process(imageInput)
            .addOnSuccessListener { visionText ->
                val detectedText = visionText.text.trim()
                if (detectedText.isNotEmpty()) {
                    Log.d("TextReader", "Detected text: $detectedText")
                }
                onTextFound(detectedText)
                imageProxy.close()
            }
            .addOnFailureListener { exception ->
                Log.e("TextReader", "ML Kit Text Recognition failed: ${exception.message}")
                imageProxy.close()
            }
    }
}
