package com.example.drishya.vision

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * On-device OCR (ML Kit) for "read this": no network, no API key, no quota, and the photo
 * never leaves the phone. Works in a stairwell with no signal.
 *
 * Indian signage is routinely bilingual, and the Latin model returns nothing at all for
 * Hindi. So each read runs the Latin and the Devanagari model side by side on the same
 * frame and keeps one result (see [choose]). SpeakerManager then picks the Hindi or English
 * voice from the script of what comes back.
 *
 * Words are re-ordered by [OcrLayout] from their bounding boxes rather than trusting ML
 * Kit's block order, so a two-column notice is read column by column.
 */
class OnDeviceOcr {

    // Lazy: the service builds this on its cold-start path, and nobody may ask to read.
    private val latin by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val devanagari by lazy {
        TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    /**
     * What one read produced. [lines] are in reading order; [confidence] is the mean word
     * confidence ML Kit reported, or null when it reported none.
     */
    data class Result(
        val lines: List<String>,
        val confidence: Float?,
        val wordCount: Int,
        val script: Script
    ) {
        val block: String get() = lines.joinToString("\n")
    }

    enum class Script { LATIN, DEVANAGARI }

    /**
     * Reads all text in [bitmap], which must already be upright (VisionManager rotates
     * captured frames). Does not recycle it — the caller owns the bitmap, and must not
     * recycle it before this returns. Returns null when both models fail.
     */
    suspend fun read(bitmap: Bitmap): Result? = coroutineScope {
        val image = InputImage.fromBitmap(bitmap, 0)
        val fromLatin = async { recognize(latin, image, Script.LATIN) }
        val fromDevanagari = async { recognize(devanagari, image, Script.DEVANAGARI) }
        choose(fromLatin.await(), fromDevanagari.await())
    }

    private suspend fun recognize(recognizer: TextRecognizer, image: InputImage, script: Script): Result? =
        suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { text ->
                    val words = ArrayList<OcrLayout.Word>()
                    val confidences = ArrayList<Float>()
                    for (block in text.textBlocks) for (line in block.lines) for (element in line.elements) {
                        val box = element.boundingBox ?: continue
                        val word = element.text.trim()
                        if (word.isEmpty()) continue
                        words.add(OcrLayout.Word(word, box.left, box.top, box.right, box.bottom))
                        confidences.add(element.confidence)
                    }
                    // No per-word boxes: keep ML Kit's own line order rather than reading nothing.
                    val lines = if (words.isNotEmpty()) OcrLayout.readingOrder(words)
                    else text.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    if (cont.isActive) {
                        cont.resume(Result(lines, meanConfidence(confidences), words.size, script))
                    }
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "On-device OCR ($script) failed: ${e.message}")
                    if (cont.isActive) cont.resume(null)
                }
        }

    companion object {
        private const val TAG = "OnDeviceOcr"

        /**
         * Keeps the Devanagari model's reading when it actually found Hindi — that model
         * reads Latin script too, so a bilingual sign comes back whole. Otherwise keeps the
         * Latin model's, which is the better reader of English-only text.
         */
        fun choose(latin: Result?, devanagari: Result?): Result? {
            if (devanagari != null && SpokenText.containsDevanagari(devanagari.block)) return devanagari
            return latin?.takeIf { it.lines.isNotEmpty() } ?: devanagari ?: latin
        }

        /**
         * Mean of the reported confidences, ignoring zeros — ML Kit reports 0 when a model
         * gives no confidence, and averaging those in would make every read sound unsure.
         */
        fun meanConfidence(confidences: List<Float>): Float? {
            val reported = confidences.filter { it > 0f }
            return if (reported.isEmpty()) null else reported.average().toFloat()
        }
    }
}
