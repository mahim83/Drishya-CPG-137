package com.example.drishya.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Priority class of a speech request. While an utterance is playing, a request of a
 * LOWER class is dropped outright (not queued) — a routine progress report must never
 * cut off, or queue behind, a turn instruction or an obstacle alert. A request of an
 * equal or higher class preempts (flushes) the current utterance.
 */
enum class SpeechClass(val priority: Int) {
    /** Imminent danger: obstacle alerts. Preempts everything, is never dropped. */
    EMERGENCY(3),

    /** Discrete navigation instructions ("Turn left...") and direct answers to the user. */
    INSTRUCTION(2),

    /** Periodic progress reports, recalibration notices. Dropped if anything is speaking. */
    PROGRESS(1),

    /** Nice-to-have commentary. Always droppable. */
    CHATTER(0)
}

/**
 * Manages the Text-To-Speech (TTS) engine for outputting assistive voice guidance instructions.
 *
 * Speech requested before the engine finishes initializing is queued and replayed once ready
 * (previously it was silently dropped, which made the app appear unresponsive right after
 * launch). Callers may pass an onDone callback to sequence actions after speech completes —
 * e.g. opening the microphone only after the "Listening" prompt has finished playing.
 *
 * Utterances carry a [SpeechClass]; see its docs for the preempt/drop policy. The legacy
 * speak(text, flush, onDone) signature maps to INSTRUCTION and is kept for UI callers.
 */
class SpeakerManager(context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null

    @Volatile
    private var isInitialized = false

    // Audio focus: announcements duck (not silence) other audio — music, and critically
    // TalkBack — instead of shouting over it, and release the focus when done speaking.
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val speechAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(speechAudioAttributes)
        .build()

    /** The voice currently loaded, so it is only switched when the script changes. */
    @Volatile
    private var activeLocale: Locale = ENGLISH_LOCALE

    private var warnedMissingHindi = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val utteranceCounter = AtomicInteger(0)
    private val doneCallbacks = HashMap<String, () -> Unit>()

    // The utterance currently owning the engine (QUEUE_FLUSH ⇒ at most one) and its class.
    // Cleared when that exact utterance finishes; a stale onDone from a flushed utterance
    // must not clear the class of the one that replaced it.
    @Volatile
    private var activeUtteranceId: String? = null

    @Volatile
    private var activeClass: SpeechClass? = null

    private data class PendingSpeech(val text: String, val klass: SpeechClass, val onDone: (() -> Unit)?)
    private val pendingSpeech = mutableListOf<PendingSpeech>()

    /**
     * The wait-for-quiet slot (see [speakWhenQuiet]). A single slot, newest wins:
     * two deferred remarks queued up would defeat the whole point of deferring.
     */
    private data class QuietSpeech(val text: String, val klass: SpeechClass, val expiresAtMs: Long)

    @Volatile
    private var pendingQuiet: QuietSpeech? = null

    init {
        // Initialize the TextToSpeech engine with application context to prevent context leaks
        tts = TextToSpeech(context.applicationContext, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = setEngineLanguage(ENGLISH_LOCALE)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                Log.e("SpeakerManager", "US English Language is not supported or missing data on this device")
            } else {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) = finishUtterance(utteranceId)

                    override fun onStop(utteranceId: String?, interrupted: Boolean) =
                        finishUtterance(utteranceId)

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) = finishUtterance(utteranceId)

                    override fun onError(utteranceId: String?, errorCode: Int) =
                        finishUtterance(utteranceId)
                })
                isInitialized = true
                Log.d("SpeakerManager", "TTS engine successfully initialized in US English")
            }
        } else {
            Log.e("SpeakerManager", "Text-To-Speech initialization failed with status: $status")
        }
        drainPending()
    }

    private fun finishUtterance(utteranceId: String?) {
        if (utteranceId != null && utteranceId == activeUtteranceId) {
            activeUtteranceId = null
            activeClass = null
            com.example.drishya.core.DrishyaState.setTtsSpeaking(false)
            audioManager.abandonAudioFocusRequest(focusRequest)
            // The channel just went quiet — a deferred remark may now take its turn.
            mainHandler.post { drainQuietSlot() }
        }
        val callback = synchronized(doneCallbacks) { doneCallbacks.remove(utteranceId) } ?: return
        mainHandler.post(callback)
    }

    /** Speaks the deferred remark if it is still fresh; expired ones vanish silently. */
    private fun drainQuietSlot() {
        val pending = pendingQuiet ?: return
        if (activeClass != null) return // something else claimed the channel first
        pendingQuiet = null
        if (System.currentTimeMillis() > pending.expiresAtMs) {
            Log.d("SpeakerManager", "Deferred speech expired unspoken: ${pending.text}")
            return
        }
        if (com.example.drishya.core.DrishyaState.isVoiceCaptureActive) return
        speak(pending.text, pending.klass)
    }

    /**
     * The polite lane: speaks [text] immediately if nothing is playing, otherwise waits
     * for the current utterance to finish and speaks then — unless [ttlMs] has passed,
     * in which case it is dropped silently (stale news is worse than no news).
     *
     * This is the missing middle between SpeakerManager's two existing behaviors (drop
     * outright / interrupt): ambient remarks like "Rahul is nearby" are worth saying,
     * but never worth cutting off a turn instruction for.
     */
    fun speakWhenQuiet(text: String, klass: SpeechClass = SpeechClass.CHATTER, ttlMs: Long = 4000L) {
        mainHandler.post {
            pendingQuiet = QuietSpeech(text, klass, System.currentTimeMillis() + ttlMs)
            if (activeClass == null) drainQuietSlot()
        }
    }

    private fun drainPending() {
        val queued = synchronized(pendingSpeech) {
            val copy = pendingSpeech.toList()
            pendingSpeech.clear()
            copy
        }
        for (item in queued) {
            if (isInitialized) {
                speak(item.text, item.klass, item.onDone)
            } else {
                // Engine failed to initialize — speech is impossible, but any chained
                // action (like starting voice recognition) must still run.
                item.onDone?.let { mainHandler.post(it) }
            }
        }
    }

    /**
     * Legacy entry point kept for existing callers. [flush] = true maps to INSTRUCTION
     * (preempts current speech), false to PROGRESS (droppable, never interrupts).
     */
    @JvmOverloads
    fun speak(text: String, flush: Boolean = true, onDone: (() -> Unit)? = null) {
        speak(text, if (flush) SpeechClass.INSTRUCTION else SpeechClass.PROGRESS, onDone)
    }

    /**
     * Speaks [text] under the priority rules of [klass] (see [SpeechClass]). [onDone] fires
     * on the main thread once this utterance finishes playing — or immediately if the
     * request is dropped or speech is impossible — so chained actions always run.
     */
    fun speak(text: String, klass: SpeechClass, onDone: (() -> Unit)? = null) {
        val engine = tts
        if (engine == null) {
            Log.w("SpeakerManager", "TTS has been destroyed. Speech aborted for: $text")
            onDone?.let { mainHandler.post(it) }
            return
        }
        if (!isInitialized) {
            Log.d("SpeakerManager", "TTS not ready yet, queueing speech: $text")
            synchronized(pendingSpeech) { pendingSpeech.add(PendingSpeech(text, klass, onDone)) }
            return
        }

        // Mic gate: while the speech recognizer is capturing the user's voice, the app
        // must not talk over it — its own TTS was drowning out spoken commands. Only
        // emergencies (obstacle alerts) may break through.
        if (com.example.drishya.core.DrishyaState.isVoiceCaptureActive && klass != SpeechClass.EMERGENCY) {
            Log.d("SpeakerManager", "Dropped ${klass.name} speech (mic is open): $text")
            onDone?.let { mainHandler.post(it) }
            return
        }

        // Priority gate: never let a lower class interrupt (or queue behind) a higher one.
        val current = activeClass
        if (current != null && klass.priority < current.priority) {
            Log.d("SpeakerManager", "Dropped ${klass.name} speech (busy with ${current.name}): $text")
            onDone?.let { mainHandler.post(it) }
            return
        }

        val utteranceId = "drishya_tts_${utteranceCounter.incrementAndGet()}"
        if (onDone != null) {
            synchronized(doneCallbacks) { doneCallbacks[utteranceId] = onDone }
        }
        activeUtteranceId = utteranceId
        activeClass = klass
        com.example.drishya.core.DrishyaState.setTtsSpeaking(true)
        // Hand the audio path back from passive listening BEFORE any sound starts:
        // guidance plays on the same stream the passive loop mutes to kill recognizer
        // beeps, so without this the user sees instructions on screen but hears nothing.
        com.example.drishya.core.DrishyaState.onAppAudioStarting?.invoke()
        audioManager.requestAudioFocus(focusRequest)
        // Read text can now come back in Hindi (Cloud Vision is given a Devanagari hint),
        // and an English voice handed Devanagari either spells it out or says nothing at
        // all. Pick the voice from the SCRIPT rather than assuming the app's own language.
        selectVoiceFor(text)
        Log.d("SpeakerManager", "Speaking [${klass.name}]: $text")
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result != TextToSpeech.SUCCESS) {
            finishUtterance(utteranceId)
        }
    }

    /** Switches the engine's voice only when the script actually changed. */
    private fun selectVoiceFor(text: String) {
        val wanted = if (com.example.drishya.vision.SpokenText.containsDevanagari(text)) {
            HINDI_LOCALE
        } else {
            ENGLISH_LOCALE
        }
        if (wanted == activeLocale) return
        if (setEngineLanguage(wanted) >= 0) {
            activeLocale = wanted
        } else if (wanted == HINDI_LOCALE) {
            // No Hindi voice installed. Say so once rather than emitting silence the user
            // cannot distinguish from the app being broken.
            if (!warnedMissingHindi) {
                warnedMissingHindi = true
                Log.w("SpeakerManager", "No Hindi voice installed — Devanagari text can't be read aloud")
            }
        }
    }

    private fun setEngineLanguage(locale: Locale): Int {
        val result = tts?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
        return result
    }

    /**
     * Immediately silences any current utterance (used right before opening the
     * microphone, so the recognizer never hears the app's own voice).
     */
    fun stopSpeaking() {
        tts?.stop()
        val staleId = activeUtteranceId
        if (staleId != null) finishUtterance(staleId)
    }

    /**
     * Stops the engine and releases resources. Must be called in Activity's onDestroy.
     */
    fun destroy() {
        Log.d("SpeakerManager", "Releasing SpeakerManager resources")
        tts?.stop()
        tts?.shutdown()
        tts = null
        isInitialized = false
        activeUtteranceId = null
        activeClass = null
        pendingQuiet = null
        com.example.drishya.core.DrishyaState.setTtsSpeaking(false)
        audioManager.abandonAudioFocusRequest(focusRequest)
        synchronized(doneCallbacks) { doneCallbacks.clear() }
        synchronized(pendingSpeech) { pendingSpeech.clear() }
    }

    private companion object {
        /** The app's original voice. Changing it changed how every announcement sounds,
         * which is not something to alter as a side effect of an OCR fix. */
        val ENGLISH_LOCALE: Locale = Locale.US
        val HINDI_LOCALE: Locale = Locale("hi", "IN")
    }
}
