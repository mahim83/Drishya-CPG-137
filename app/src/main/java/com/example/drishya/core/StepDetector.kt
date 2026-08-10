package com.example.drishya.core

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import com.example.drishya.navigation.IndoorRouter
import kotlin.math.PI
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Production-grade Step Detection Pipeline.
 *
 * Uses the same algorithm as Play Store pedometer apps:
 *   1. Compute accelerometer vector magnitude.
 *   2. Apply an exponential moving average (EMA) low-pass filter to smooth out noise.
 *   3. Track a dynamic adaptive threshold (midpoint of recent peak and valley).
 *   4. Count one step per complete oscillation cycle (rising cross → falling cross).
 *   5. Validate with cadence window (250ms–2000ms between steps) to reject jitter and sprints.
 *
 * A fused rotation vector sensor provides absolute device heading (no manual
 * gyro integration/drift correction needed). Each verified stride is projected
 * into a 2D grid displacement using that heading and forwarded to the
 * IndoorRouter asynchronously — true dead reckoning, not destination-biased.
 */
class StepDetector(
    context: Context,
    private val indoorRouter: IndoorRouter
) : SensorEventListener {

    private val TAG = "SENSOR_TRACKING"
    private val appContext = context.applicationContext
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    // NOTE: TYPE_STEP_DETECTOR is deliberately NOT used. On this project's test hardware
    // (OnePlus) it fires a single spurious event at registration and then goes silent for
    // entire walks — as a counting source it only ever injected phantom steps or, worse,
    // logic that trusted it starved the working accelerometer pipeline.
    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    // Fused orientation sensor for heading. GAME_ROTATION_VECTOR (gyro+accel only, no
    // magnetometer) is preferred indoors since building steel/electronics distort the
    // magnetic field; ROTATION_VECTOR is the fallback for devices without a gyroscope.
    private val rotationVectorSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val prefs = context.applicationContext
        .getSharedPreferences("drishya_prefs", Context.MODE_PRIVATE)

    // Starts at ~0.75m/step (realistic adult step length) and self-calibrates over time
    // from OCR landmark fixes (see IndoorRouter.onStrideCalibrated) — persisted so each
    // user's estimate improves across sessions instead of resetting on every launch.
    @Volatile
    var strideLengthM: Float = prefs.getFloat(PREF_STRIDE_LENGTH, DEFAULT_STRIDE_LENGTH_M)
        private set

    /**
     * Blends in a freshly measured stride sample (exponential smoothing, so one noisy
     * calibration fix can't swing the estimate too far) and persists the result.
     */
    fun updateStrideLength(measuredStrideM: Float) {
        val clamped = measuredStrideM.coerceIn(MIN_STRIDE_LENGTH_M, MAX_STRIDE_LENGTH_M)
        strideLengthM = strideLengthM * 0.7f + clamped * 0.3f
        prefs.edit().putFloat(PREF_STRIDE_LENGTH, strideLengthM).apply()
        Log.d(TAG, "Stride length calibrated to %.3fm/step (sample=%.3fm)".format(strideLengthM, measuredStrideM))
    }

    // ── Heading (device orientation) ──
    // Absolute device azimuth in radians as reported by the rotation sensor (-PI..PI).
    @Volatile
    private var currentAzimuthRad = 0.0f

    // Azimuth captured as the "forward" reference the moment tracking starts.
    // All headings fed to IndoorRouter are relative to this baseline.
    @Volatile
    private var baselineAzimuthRad = 0.0f
    private var baselineCaptured = false

    /**
     * Latest heading relative to the session baseline (radians, -PI..PI, positive =
     * turned right/clockwise). Continuously updated by the rotation sensor, so callers
     * (IndoorRouter turn confirmation) see the user's facing even between steps.
     */
    @Volatile
    var currentRelativeHeading: Float = 0f
        private set

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    // True when the accelerometer is being used for step detection.
    private var isUsingAccelerometerFallback = false

    // The actual detection algorithm — pure Kotlin so recorded traces replay through the
    // EXACT same code in JVM tests. All tuning constants live there.
    private val core = StepDetectionCore()

    /** When set, raw sensor samples and step events are streamed to a trace file for
     * offline replay/regression analysis. Wired by the foreground service. */
    @Volatile
    var traceRecorder: TraceRecorder? = null
    private var lastRecordedHeading = Float.NaN

    /** Last direction written to the log, so unchanged samples stay silent. */
    private var lastLoggedDirection: String? = null

    // Background coroutine scope for off-thread position calculations
    private val computeScope = CoroutineScope(Dispatchers.Default)

    // Triggered on every verified footstep (after position update completes), carrying the
    // relative heading used for that step so callers don't need a separate reference back here.
    var onStepDetected: ((Float) -> Unit)? = null

    fun start() {
        Log.i(TAG, "=== StepDetector START ===")

        // --- Step source: accelerometer only (see note at stepDetectorSensor removal) ---
        if (accelerometer != null) {
            val accelRegistered = sensorManager.registerListener(
                this, accelerometer, SensorManager.SENSOR_DELAY_GAME
            )
            isUsingAccelerometerFallback = accelRegistered
            Log.i(TAG, "Accelerometer registered=$accelRegistered (sole step source)")
        } else {
            isUsingAccelerometerFallback = false
            Log.e(TAG, "Accelerometer sensor not available — step counting disabled!")
        }

        // --- Rotation vector (always registered for fused heading tracking) ---
        if (rotationVectorSensor != null) {
            val rotationRegistered = sensorManager.registerListener(
                this, rotationVectorSensor, SensorManager.SENSOR_DELAY_GAME
            )
            if (rotationRegistered) {
                Log.d(TAG, "Rotation vector (${rotationVectorSensor.stringType}) registered for heading tracking")
            } else {
                Log.w(TAG, "Rotation vector registerListener failed — heading will stay at baseline")
            }
        } else {
            Log.w(TAG, "No rotation vector sensor available — heading will stay at baseline")
        }

        // Reset all state
        resetFilterState()
    }

    private fun resetFilterState() {
        baselineCaptured = false
        core.reset()
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        isUsingAccelerometerFallback = false
        Log.d(TAG, "=== StepDetector STOP — all listeners unregistered ===")
        // The service restarts itself whenever a map is saved, so a scope left running
        // here would accumulate one live position-maths coroutine per restart.
        computeScope.cancel()
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                currentAzimuthRad = orientationAngles[0] // -PI..PI, 0=sensor's own North/start reference

                if (!baselineCaptured) {
                    // First reading after start()/reset — this is "forward" for this session.
                    baselineAzimuthRad = currentAzimuthRad
                    baselineCaptured = true
                }

                // Positive = turned right (clockwise), negative = turned left (per Android's
                // azimuth convention: azimuth increases as the device rotates clockwise).
                val relativeHeading = normalizeAngle(currentAzimuthRad - baselineAzimuthRad)
                currentRelativeHeading = relativeHeading

                // Trace heading changes (not every 50Hz sample — only meaningful movement)
                if (lastRecordedHeading.isNaN() ||
                    kotlin.math.abs(normalizeAngle(relativeHeading - lastRecordedHeading)) > 0.03f
                ) {
                    lastRecordedHeading = relativeHeading
                    traceRecorder?.heading(System.currentTimeMillis(), relativeHeading)
                }

                val direction = when {
                    relativeHeading in -0.4f..0.4f -> "Facing Forward"
                    relativeHeading > 1.2f -> "Turned RIGHT"
                    relativeHeading < -1.2f -> "Turned LEFT"
                    else -> "Turning..."
                }
                DrishyaState.updateDirection(direction)

                // Log only on a CHANGE of direction. This used to format a string and write
                // a log line for every sample — fifty a second, forever — which burned the
                // sensor thread and buried every other message in logcat.
                if (direction != lastLoggedDirection) {
                    lastLoggedDirection = direction
                    Log.d(
                        "DRISHYA_DIRECTION",
                        "DIRECTION: %s  |  heading=%.4f rad".format(direction, relativeHeading)
                    )
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (!isUsingAccelerometerFallback) return
                processAccelerometerStep(event)
            }
        }
    }

    /**
     * Computes the sample magnitude, streams it to the trace recorder, and lets the pure
     * StepDetectionCore decide whether it completes a step (see its docs for the pipeline).
     */
    private fun processAccelerometerStep(event: SensorEvent) {
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val rawMagnitude = sqrt(x * x + y * y + z * z)
        val now = System.currentTimeMillis()

        traceRecorder?.accel(now, x, y, z)

        val emitted = core.processSample(now, rawMagnitude)

        // Periodic telemetry EVERY ~3s regardless of gate state, so field diagnosis can
        // see the real signal level even when it's below the gate.
        if (core.sampleCount % 150 == 0) {
            Log.i(
                TAG,
                "accel raw=%.2f filt=%.2f amp=%.2f thr=%.2f".format(
                    rawMagnitude, core.filteredMagnitude, core.signalAmplitude, core.dynamicThreshold
                )
            )
        }

        if (emitted > 0) {
            triggerStepEvent("ACCEL_PRIMARY", stepCount = emitted)
        }
    }

    private fun triggerStepEvent(source: String, stepCount: Int = 1) {
        // Capture the heading synchronously on the sensor thread before hopping to
        // the compute scope, so a late-arriving rotation sample can't shift it mid-step.
        val heading = normalizeAngle(currentAzimuthRad - baselineAzimuthRad)
        val stride = strideLengthM
        traceRecorder?.step(System.currentTimeMillis(), heading, stepCount)
        computeScope.launch {
            // INFO level: OEM builds (OnePlus) drop DEBUG logs, and step events are the
            // single most important diagnostic when navigation misbehaves in the field.
            Log.i(TAG, "Step x$stepCount [$source] stride=${stride}m heading=%.4f rad".format(heading))
            repeat(stepCount) {
                indoorRouter.recordStep(stride, heading)
                onStepDetected?.invoke(heading)
            }
        }
    }

    private fun normalizeAngle(angleRad: Float): Float {
        var a = angleRad
        while (a > PI) a -= (2 * PI).toFloat()
        while (a < -PI) a += (2 * PI).toFloat()
        return a
    }

    /**
     * Re-captures the current device azimuth as the new "forward" baseline.
     * Call this whenever a fresh navigation session starts so headings are
     * measured relative to the direction the user is facing right now.
     */
    fun resetHeading() {
        baselineCaptured = false
        Log.d(TAG, "Heading baseline will be recaptured on next rotation sample")
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // No-op
    }

    companion object {
        // v2 key: the old default (0.75 m — a brisk outdoor stride) over-estimated
        // distance for careful indoor walking and had been persisted, so a fresh key
        // resets everyone to the more realistic indoor default below.
        private const val PREF_STRIDE_LENGTH = "stride_length_m_v2"
        private const val DEFAULT_STRIDE_LENGTH_M = 0.6f
        private const val MIN_STRIDE_LENGTH_M = 0.4f
        private const val MAX_STRIDE_LENGTH_M = 1.1f
    }
}

