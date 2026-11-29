package com.example.drishya.wakeword

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.drishya.voice.VoiceLog
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import org.tensorflow.lite.Interpreter

/**
 * Always-on, on-device wake-word detection ("Hey Jarvis"), the way phone assistants do it.
 *
 * A small keyword model listens to the raw microphone continuously — offline, silent, no
 * restarting every few seconds — and only when it hears the phrase does the app open the
 * system speech recogniser for the command. That removes, at the root, the three field
 * problems of using the recogniser as the wake word: it couldn't hear the bare name
 * ("no match"), it failed whenever Wi-Fi did, and each re-arm beeped.
 *
 * Owns the microphone while running. [stop] releases it, which MUST happen before the
 * speech recogniser opens — Android gives the mic to one capture at a time.
 */
class WakeWordListener(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var thread: Thread? = null
    @Volatile private var running = false

    private var mel: Interpreter? = null
    private var emb: Interpreter? = null
    private var wake: Interpreter? = null
    private var pipeline: WakeWordPipeline? = null

    /** False if the models could not be loaded; callers fall back to the old loop. */
    val isAvailable: Boolean get() = pipeline != null

    /** While true, detections are ignored (e.g. the app itself is saying "Hey Jarvis"). */
    @Volatile var suppressed: () -> Boolean = { false }

    init {
        try {
            val options = Interpreter.Options().apply { numThreads = 1 }
            mel = Interpreter(load("wakeword/melspectrogram.tflite"), options).also {
                it.resizeInput(0, intArrayOf(1, WakeWordPipeline.CONTEXT_SAMPLES + WakeWordPipeline.STEP_SAMPLES))
                it.allocateTensors()
            }
            emb = Interpreter(load("wakeword/embedding_model.tflite"), options)
            wake = Interpreter(load("wakeword/wake_model.tflite"), options)
            pipeline = WakeWordPipeline(::runMel, ::runEmbedding, ::runClassifier, THRESHOLD, COOLDOWN_MS)
            Log.i(TAG, "Wake-word engine ready")
        } catch (e: Exception) {
            Log.e(TAG, "Wake-word engine unavailable: ${e.message}", e)
            pipeline = null
        }
    }

    /** Starts listening; [onDetected] runs on the main thread. No-op if already running. */
    @SuppressLint("MissingPermission") // checked by the service before starting
    fun start(onDetected: () -> Unit) {
        val p = pipeline ?: return
        if (running) return
        running = true
        p.reset()
        thread = Thread({ captureLoop(p, onDetected) }, "WakeWord").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    /** Stops and releases the microphone; returns once it is released. */
    fun stop() {
        running = false
        val t = thread ?: return
        thread = null
        if (t !== Thread.currentThread()) t.join(500)
    }

    fun release() {
        stop()
        mel?.close(); emb?.close(); wake?.close()
        mel = null; emb = null; wake = null; pipeline = null
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop(p: WakeWordPipeline, onDetected: () -> Unit) {
        val minBuf = AudioRecord.getMinBufferSize(
            WakeWordPipeline.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                WakeWordPipeline.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, WakeWordPipeline.STEP_SAMPLES * 2 * 4)
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord failed: ${e.message}")
            running = false
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord not initialised (mic busy or no permission)")
            record.release()
            running = false
            return
        }
        VoiceLog.record(VoiceLog.Stage.WAKE, "wake engine listening")
        val buf = ShortArray(WakeWordPipeline.STEP_SAMPLES)
        var lastLoggedScoreAt = 0L
        try {
            record.startRecording()
            while (running) {
                val n = record.read(buf, 0, buf.size)
                if (n <= 0) continue
                val now = System.currentTimeMillis()
                val chunk = if (n == buf.size) buf else buf.copyOf(n)
                val fired = p.accept(chunk, now)
                // Near-misses are the evidence for tuning the threshold; log them sparingly.
                if (p.lastScore >= 0.2f && now - lastLoggedScoreAt > 500) {
                    lastLoggedScoreAt = now
                    VoiceLog.record(VoiceLog.Stage.WAKE, "wake score %.2f".format(p.lastScore))
                }
                if (fired) {
                    if (suppressed()) {
                        VoiceLog.record(VoiceLog.Stage.WAKE, "wake heard but suppressed (app speaking)")
                        continue
                    }
                    VoiceLog.record(VoiceLog.Stage.WAKE, "WAKE WORD detected (score %.2f)".format(p.lastScore))
                    running = false
                    mainHandler.post(onDetected)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Wake-word capture failed: ${e.message}")
        } finally {
            try { record.stop() } catch (_: Exception) {}
            record.release()
            running = false
        }
    }

    // ── The three networks ──

    private fun runMel(audio: FloatArray): Array<FloatArray> {
        val m = mel!!
        val outShape = m.getOutputTensor(0).shape() // [1, 1, frames, 32]
        val out = Array(1) { Array(1) { Array(outShape[2]) { FloatArray(WakeWordPipeline.MEL_BINS) } } }
        m.run(arrayOf(audio), out)
        return out[0][0]
    }

    private fun runEmbedding(window: Array<FloatArray>): FloatArray {
        val input = Array(1) { Array(WakeWordPipeline.MEL_WINDOW) { f -> Array(WakeWordPipeline.MEL_BINS) { b -> floatArrayOf(window[f][b]) } } }
        val out = Array(1) { Array(1) { Array(1) { FloatArray(WakeWordPipeline.EMBEDDING_SIZE) } } }
        emb!!.run(input, out)
        return out[0][0][0]
    }

    private fun runClassifier(features: Array<FloatArray>): Float {
        val out = Array(1) { FloatArray(1) }
        wake!!.run(arrayOf(features), out)
        return out[0][0]
    }

    private fun load(asset: String): MappedByteBuffer {
        val fd = context.assets.openFd(asset)
        FileInputStream(fd.fileDescriptor).use { stream ->
            return stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
    }

    private companion object {
        const val TAG = "WakeWord"
        /** openWakeWord's recommended default; the field log's "wake score" lines tune it. */
        const val THRESHOLD = 0.5f
        const val COOLDOWN_MS = 1500L
    }
}
