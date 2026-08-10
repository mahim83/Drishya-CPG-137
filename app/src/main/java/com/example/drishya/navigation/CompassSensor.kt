package com.example.drishya.navigation

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log

/**
 * Feeds TRUE-north compass readings into [OutdoorHeading].
 *
 * Uses TYPE_ROTATION_VECTOR — the magnetometer-inclusive fusion — which is the opposite of
 * the choice made indoors, and deliberately so: indoors the magnetometer is the problem
 * (building steel), outdoors it is the only thing that knows which way north is while the
 * user stands still.
 *
 * Readings are corrected from MAGNETIC to TRUE north via [GeomagneticField]. Skipping that
 * is a silent error of several degrees — enough to name the wrong side of a junction — and
 * it varies by where on earth the user is, so it has to come from their actual position.
 */
class CompassSensor(
    context: Context,
    private val heading: OutdoorHeading
) : SensorEventListener {

    private val sensorManager =
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val rotationVector: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)

    private val rotationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)

    /** Magnetic-to-true correction for the user's position; 0 until a fix arrives. */
    @Volatile
    private var declinationDeg = 0f

    @Volatile
    private var running = false

    /** True when this device can produce an absolute heading at all. */
    val isAvailable: Boolean get() = rotationVector != null

    fun start() {
        if (running) return
        val sensor = rotationVector
        if (sensor == null) {
            Log.w(TAG, "No rotation vector sensor — outdoor turn directions unavailable")
            return
        }
        running = true
        // UI rate is plenty: a walking pedestrian's facing changes slowly, and a faster
        // rate would burn battery for readings the announcer never consults.
        sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
        Log.i(TAG, "Compass started")
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager.unregisterListener(this)
        Log.i(TAG, "Compass stopped")
    }

    /**
     * Updates the magnetic declination for the user's current position. Called whenever a
     * GPS fix lands — declination is location-dependent, so a fixed constant would be
     * wrong for anyone who travels.
     */
    fun updateDeclination(latitude: Double, longitude: Double, altitudeM: Float = 0f) {
        if (latitude == 0.0 && longitude == 0.0) return
        declinationDeg = GeomagneticField(
            latitude.toFloat(),
            longitude.toFloat(),
            altitudeM,
            System.currentTimeMillis()
        ).declination
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val e = event ?: return
        if (e.sensor.type != Sensor.TYPE_ROTATION_VECTOR &&
            e.sensor.type != Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR
        ) return

        SensorManager.getRotationMatrixFromVector(rotationMatrix, e.values)
        SensorManager.getOrientation(rotationMatrix, orientation)
        val magneticDeg = Math.toDegrees(orientation[0].toDouble()).toFloat()
        heading.noteCompass(OutdoorHeading.normalize(magneticDeg + declinationDeg))
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Low accuracy usually means the magnetometer wants a figure-of-eight wave. We do
        // not nag the user about it — the GPS-bearing path covers them while walking, which
        // is when a wrong heading would actually send them somewhere.
        if (accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) {
            Log.d(TAG, "Compass accuracy low ($accuracy) — leaning on GPS bearing")
        }
    }

    companion object {
        private const val TAG = "CompassSensor"
    }
}
