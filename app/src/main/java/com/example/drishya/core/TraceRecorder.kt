package com.example.drishya.core

import android.content.Context
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Streams one navigation session's raw sensor data and navigation events to a JSONL file
 * so real walks become replayable JVM regression tests (see TraceReplayer in test sources).
 *
 * One line per event, keyed by "k":
 *   {"t":<ms>,"k":"a","x":..,"y":..,"z":..}   accelerometer sample (full rate)
 *   {"t":<ms>,"k":"h","v":<rad>}              relative heading (recorded on change)
 *   {"t":<ms>,"k":"s","h":<rad>,"n":<count>}  emitted step(s) with captured heading
 *   {"t":<ms>,"k":"goal","g":"WASHROOM"}      navigation goal activated
 *   {"t":<ms>,"k":"fix","node":"WASHROOM"}    OCR landmark recalibration (ground truth)
 *
 * Files live in filesDir/traces/ (~200KB per minute of walking); only the newest
 * [MAX_TRACES] are kept. Pull them with:
 *   adb shell run-as com.example.drishya ls files/traces
 */
class TraceRecorder(context: Context) {

    private val TAG = "TraceRecorder"
    private var writer: BufferedWriter? = null
    private var lineCount = 0

    init {
        try {
            val dir = File(context.filesDir, "traces")
            dir.mkdirs()
            // Rotation: keep only the newest traces (oldest deleted before opening a new one).
            dir.listFiles { f -> f.name.endsWith(".jsonl") }
                ?.sortedByDescending { it.name }
                ?.drop(MAX_TRACES - 1)
                ?.forEach { it.delete() }

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "trace_$stamp.jsonl")
            writer = BufferedWriter(FileWriter(file), 1 shl 16)
            Log.i(TAG, "Recording sensor trace to ${file.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Trace recording unavailable: ${e.message}")
            writer = null
        }
    }

    fun accel(t: Long, x: Float, y: Float, z: Float) =
        write("""{"t":$t,"k":"a","x":${fmt(x)},"y":${fmt(y)},"z":${fmt(z)}}""")

    fun heading(t: Long, headingRad: Float) =
        write("""{"t":$t,"k":"h","v":${fmt(headingRad)}}""")

    fun step(t: Long, headingRad: Float, count: Int) =
        write("""{"t":$t,"k":"s","h":${fmt(headingRad)},"n":$count}""")

    fun goal(t: Long, goalToken: String) =
        write("""{"t":$t,"k":"goal","g":"$goalToken"}""")

    fun fix(t: Long, nodeId: String) =
        write("""{"t":$t,"k":"fix","node":"$nodeId"}""")

    @Synchronized
    private fun write(line: String) {
        val w = writer ?: return
        try {
            w.write(line)
            w.newLine()
            // Flush periodically, not per-line: a crash loses ≤ ~2s of samples but the
            // 50Hz accel stream never blocks the sensor thread on disk I/O.
            if (++lineCount % 100 == 0) w.flush()
        } catch (e: Exception) {
            Log.e(TAG, "Trace write failed, disabling recording: ${e.message}")
            writer = null
        }
    }

    @Synchronized
    fun close() {
        try {
            writer?.flush()
            writer?.close()
        } catch (_: Exception) {
        }
        writer = null
    }

    private fun fmt(v: Float) = "%.4f".format(Locale.US, v)

    companion object {
        private const val MAX_TRACES = 10
    }
}
