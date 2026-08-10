package com.example.drishya.core

/**
 * The step-detection ALGORITHM, extracted from StepDetector as pure Kotlin (no Android
 * imports) so recorded sensor traces can be replayed through it in JVM tests. All tuning
 * constants live here; StepDetector owns only the sensor plumbing around it.
 *
 * Pipeline (same as Play Store pedometers, tuned in the field on this project's hardware):
 *   raw magnitude → EMA low-pass → adaptive peak/valley threshold → rising-edge crossing
 *   → cadence gate (400–2000ms) → walking-rhythm confirmation → emit-rate limit.
 *
 * [processSample] returns how many steps this sample emits: usually 0 or 1; 2 when the
 * rhythm confirmation releases a held-back first step together with its confirming step.
 */
class StepDetectionCore {

    // ── Low-pass filter ──
    // EMA smoothing factor: 0.1 = heavy smoothing (rejects noise), 0.3 = light smoothing.
    // 0.25 proved right in field testing: light enough to keep real steps, heavy enough
    // to merge the double vibration peaks (heel strike + push-off) of a single stride —
    // lighter smoothing counted each stride twice.
    private val EMA_ALPHA = 0.25f

    /** Latest filtered signal value — exposed read-only for telemetry logging. */
    var filteredMagnitude = 0f
        private set
    private var isFilterInitialized = false

    // ── Adaptive dynamic threshold ──
    // Tracks the running peak and valley of the filtered signal,
    // then sets the threshold at their midpoint. This adapts to any walking intensity.
    private var recentPeak = 0f
    private var recentValley = Float.MAX_VALUE

    /** Current adaptive threshold — exposed read-only for telemetry logging. */
    var dynamicThreshold = GRAVITY_EARTH
        private set

    // Applied EVERY sample (~50 Hz), so this must be very close to 1: at 0.9 the
    // peak/valley band halved every ~0.14 s and collapsed below the amplitude gate
    // between steps, which made the detector miss most real steps.
    private val THRESHOLD_DECAY = 0.99f

    // ── Zero-crossing step detection ──
    // A step is counted when the filtered signal crosses ABOVE the threshold (rising edge)
    // after having been BELOW it. One rising cross = one step.
    private var isAboveThreshold = false
    private var lastStepTimeMs = 0L
    private val MIN_STEP_INTERVAL_MS = 400L   // Min ~2.5 steps/sec — rejects a stride's second vibration peak
    private val MAX_STEP_INTERVAL_MS = 2000L  // Max ~0.5 steps/sec (very slow walk)

    // Minimum peak-to-valley swing (m/s²) for the signal to count as walking at all.
    // 0.8 proved right in field testing — lower gates counted hand movement as steps.
    private val AMPLITUDE_GATE = 0.8f

    // Walking-rhythm confirmation: the first candidate step after a pause is held back
    // and only emitted once a second candidate follows at walking cadence.
    private var hasPendingFirstStep = false

    /** Samples seen since reset — exposed read-only for telemetry pacing. */
    var sampleCount = 0
        private set
    private val WARMUP_SAMPLES = 20  // Wait for filter to stabilize before detecting

    // Minimum spacing between EMITTED steps regardless of source (~max 3.3 steps/sec).
    private var lastEmittedStepMs = 0L
    private val MIN_EMIT_INTERVAL_MS = 300L

    /** Peak-to-valley swing of the filtered signal — exposed for telemetry logging. */
    val signalAmplitude: Float
        get() = recentPeak - recentValley

    /**
     * Feeds one accelerometer sample (vector magnitude, m/s²) stamped at [timestampMs].
     * Returns the number of steps to emit for this sample (0, 1, or 2).
     */
    fun processSample(timestampMs: Long, magnitude: Float): Int {
        // 1. Apply EMA low-pass filter to smooth out high-frequency noise
        if (!isFilterInitialized) {
            filteredMagnitude = magnitude
            isFilterInitialized = true
            return 0
        }
        filteredMagnitude = EMA_ALPHA * magnitude + (1f - EMA_ALPHA) * filteredMagnitude

        // 2. Allow filter to stabilize during warmup period
        sampleCount++
        if (sampleCount < WARMUP_SAMPLES) return 0

        // 3. Update running peak and valley trackers
        if (filteredMagnitude > recentPeak) recentPeak = filteredMagnitude
        if (filteredMagnitude < recentValley) recentValley = filteredMagnitude

        // 4. Compute adaptive threshold = midpoint between peak and valley
        dynamicThreshold = (recentPeak + recentValley) / 2f

        // 5. Decay peak/valley slowly towards the threshold so they adapt over time
        recentPeak = recentPeak * THRESHOLD_DECAY + dynamicThreshold * (1f - THRESHOLD_DECAY)
        recentValley = recentValley * THRESHOLD_DECAY + dynamicThreshold * (1f - THRESHOLD_DECAY)

        // 6. Require minimum separation between peak and valley to reject noise when
        // stationary. Walking with the phone held out in front gives a much weaker
        // filtered signal than pocket/torso carry; stationary hand tremor stays around
        // 0.1–0.3, so this still gates it out.
        if (signalAmplitude < AMPLITUDE_GATE) return 0

        // 7. Zero-crossing detection: one step candidate per rising edge
        val wasAbove = isAboveThreshold
        isAboveThreshold = filteredMagnitude > dynamicThreshold
        if (wasAbove || !isAboveThreshold) return 0

        // Rising cross detected — validate cadence + walking rhythm
        val timeSinceLastStep = timestampMs - lastStepTimeMs
        return when {
            lastStepTimeMs == 0L || timeSinceLastStep > MAX_STEP_INTERVAL_MS -> {
                // Isolated candidate after startup or a pause. Real walking is
                // rhythmic, so hold this one un-emitted until a second candidate
                // arrives at walking cadence — a single jolt from lifting, tilting,
                // or swinging the phone therefore never counts as a step.
                lastStepTimeMs = timestampMs
                hasPendingFirstStep = true
                0
            }
            timeSinceLastStep >= MIN_STEP_INTERVAL_MS -> {
                lastStepTimeMs = timestampMs
                // Global rate limit on emissions; the held first step released by rhythm
                // confirmation is deliberate and rides along with its confirming step.
                if (timestampMs - lastEmittedStepMs < MIN_EMIT_INTERVAL_MS) {
                    0
                } else {
                    lastEmittedStepMs = timestampMs
                    if (hasPendingFirstStep) {
                        hasPendingFirstStep = false
                        2
                    } else {
                        1
                    }
                }
            }
            // < MIN_STEP_INTERVAL_MS: too fast (jitter/double peak) — skip
            else -> 0
        }
    }

    fun reset() {
        filteredMagnitude = 0f
        isFilterInitialized = false
        recentPeak = 0f
        recentValley = Float.MAX_VALUE
        dynamicThreshold = GRAVITY_EARTH
        isAboveThreshold = false
        lastStepTimeMs = 0L
        hasPendingFirstStep = false
        sampleCount = 0
        lastEmittedStepMs = 0L
    }

    companion object {
        // Mirrors SensorManager.GRAVITY_EARTH without the Android dependency.
        private const val GRAVITY_EARTH = 9.80665f
    }
}
