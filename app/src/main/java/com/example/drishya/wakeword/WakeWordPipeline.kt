package com.example.drishya.wakeword

import kotlin.math.max

/**
 * openWakeWord's streaming feature pipeline, in pure Kotlin (JVM-tested, WakeWordPipelineTest).
 * The three networks are passed in as functions, so this class owns only the buffering:
 *
 *  1. Audio arrives in any size and is stepped in [STEP_SAMPLES] (80 ms at 16 kHz).
 *  2. Each step, the melspectrogram model sees the new 1280 samples plus the previous 480
 *     ([CONTEXT_SAMPLES]) as raw int16-scale floats, and returns frames of 32 mel bins.
 *     Frames are scaled `x / 10 + 2`, exactly as openWakeWord does before the embedding.
 *  3. The embedding model sees the latest [MEL_WINDOW] frames and returns 96 features.
 *  4. Once [FEATURE_WINDOW] embeddings exist (~1.3 s of audio), the wake-word classifier
 *     scores the latest 16. A score ≥ [threshold] fires — once per [cooldownMs].
 *
 * Why a dedicated detector at all: the phone's speech recogniser returned "no match" for
 * the bare word "Drishya" in most field attempts (see CLAUDE.md). A keyword model trained on
 * the phrase hears it; a dictation engine guesses at it.
 */
class WakeWordPipeline(
    private val melspectrogram: (FloatArray) -> Array<FloatArray>,
    private val embedding: (Array<FloatArray>) -> FloatArray,
    private val classifier: (Array<FloatArray>) -> Float,
    private val threshold: Float = 0.5f,
    private val cooldownMs: Long = 1500L
) {

    private var pending = ShortArray(STEP_SAMPLES * 4)
    private var pendingCount = 0
    private val context = FloatArray(CONTEXT_SAMPLES)
    private val melFrames = ArrayDeque<FloatArray>()
    private val features = ArrayDeque<FloatArray>()
    private var lastFiredAtMs = Long.MIN_VALUE / 2

    /** The most recent classifier score, for diagnostics. */
    var lastScore: Float = 0f
        private set

    init {
        reset()
    }

    /** Forgets all audio. Call when the mic was handed to someone else and comes back. */
    fun reset() {
        pendingCount = 0
        context.fill(0f)
        melFrames.clear()
        // openWakeWord starts its mel buffer as ones (already in the scaled domain).
        repeat(MEL_WINDOW) { melFrames.addLast(FloatArray(MEL_BINS) { 1f }) }
        features.clear()
        lastScore = 0f
    }

    /**
     * Feeds 16 kHz mono PCM. Returns true if the wake word was detected by this audio.
     * At most one detection per call, and at most one per [cooldownMs].
     */
    fun accept(samples: ShortArray, nowMs: Long): Boolean {
        if (pendingCount + samples.size > pending.size) {
            pending = pending.copyOf(max(pending.size * 2, pendingCount + samples.size))
        }
        System.arraycopy(samples, 0, pending, pendingCount, samples.size)
        pendingCount += samples.size

        var fired = false
        var offset = 0
        while (pendingCount - offset >= STEP_SAMPLES) {
            if (step(pending, offset, nowMs) && !fired) fired = true
            offset += STEP_SAMPLES
        }
        if (offset > 0) {
            System.arraycopy(pending, offset, pending, 0, pendingCount - offset)
            pendingCount -= offset
        }
        return fired
    }

    private fun step(buf: ShortArray, offset: Int, nowMs: Long): Boolean {
        // 1. Melspectrogram over context + the new step, in raw int16 scale.
        val input = FloatArray(CONTEXT_SAMPLES + STEP_SAMPLES)
        System.arraycopy(context, 0, input, 0, CONTEXT_SAMPLES)
        for (i in 0 until STEP_SAMPLES) input[CONTEXT_SAMPLES + i] = buf[offset + i].toFloat()
        System.arraycopy(input, STEP_SAMPLES, context, 0, CONTEXT_SAMPLES)

        for (frame in melspectrogram(input)) {
            melFrames.addLast(FloatArray(MEL_BINS) { frame[it] / 10f + 2f })
        }
        while (melFrames.size > MEL_WINDOW) melFrames.removeFirst()

        // 2. One embedding per step, from the latest 76 frames.
        features.addLast(embedding(melFrames.toTypedArray()))
        while (features.size > FEATURE_WINDOW) features.removeFirst()
        if (features.size < FEATURE_WINDOW) return false

        // 3. Score the latest 16 embeddings.
        val score = classifier(features.toTypedArray())
        lastScore = score
        if (score >= threshold && nowMs - lastFiredAtMs >= cooldownMs) {
            lastFiredAtMs = nowMs
            return true
        }
        return false
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val STEP_SAMPLES = 1280
        const val CONTEXT_SAMPLES = 480
        const val MEL_BINS = 32
        const val MEL_WINDOW = 76
        const val EMBEDDING_SIZE = 96
        const val FEATURE_WINDOW = 16
    }
}
