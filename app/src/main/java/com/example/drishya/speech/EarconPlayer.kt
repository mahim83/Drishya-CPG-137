package com.example.drishya.speech

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Instant non-speech signals (earcons + haptics) for time-critical alerts.
 *
 * TTS takes hundreds of milliseconds to start speaking; a tone fires in ~10ms. Urgent
 * events therefore lead with an earcon so the user reacts immediately, and the spoken
 * detail follows. Tones use the system ToneGenerator (no audio assets needed) and
 * haptics use the vibrator, both fully offline.
 */
class EarconPlayer(context: Context) {

    private val TAG = "EarconPlayer"

    private var toneGenerator: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, TONE_VOLUME)
    } catch (e: RuntimeException) {
        // Some devices refuse a ToneGenerator when audio resources are exhausted —
        // degrade to haptics-only rather than crash the navigation service.
        Log.e(TAG, "ToneGenerator unavailable: ${e.message}")
        null
    }

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    /** Imminent hazard (obstacle in path): urgent double beep + strong buzz. */
    fun hazard() {
        playTone(ToneGenerator.TONE_PROP_BEEP2, 200)
        vibrate(250, strong = true)
    }

    /** Attention cue preceding a navigation correction ("Other way…", veer, LOST). */
    fun attention() {
        playTone(ToneGenerator.TONE_PROP_BEEP, 120)
        vibrate(120, strong = false)
    }

    /**
     * Quiet presence blip: "obstacle noted, not in your way". Used while navigating so
     * route instructions keep the voice — a 60ms pip conveys the same awareness that a
     * two-second spoken sentence used to interrupt guidance for.
     */
    fun soft() {
        playTone(ToneGenerator.TONE_CDMA_PIP, 60)
        vibrate(40, strong = false)
    }

    /** "Mic is open, speak now" cue — replaces the spoken word "Listening", which took
     * ~1.5s during which users were already talking into a closed microphone. */
    fun listening() {
        playTone(ToneGenerator.TONE_PROP_ACK, 130)
        vibrate(60, strong = false)
    }

    private fun playTone(tone: Int, durationMs: Int) {
        try {
            // Earcons play on STREAM_MUSIC, which passive listening keeps muted to kill
            // recognizer beeps — hand the audio path back first or hazards go silent.
            com.example.drishya.core.DrishyaState.onAppAudioStarting?.invoke()
            toneGenerator?.startTone(tone, durationMs)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Tone playback failed: ${e.message}")
        }
    }

    private fun vibrate(durationMs: Long, strong: Boolean) {
        val v = vibrator ?: return
        try {
            val amplitude = if (strong) VibrationEffect.DEFAULT_AMPLITUDE else 80
            v.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Vibration failed: ${e.message}")
        }
    }

    fun release() {
        toneGenerator?.release()
        toneGenerator = null
    }

    companion object {
        // 0..100; loud enough to cut through ambience without masking the TTS that follows.
        private const val TONE_VOLUME = 85
    }
}
