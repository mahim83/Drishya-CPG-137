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
import com.example.drishya.core.DrishyaState
import com.example.drishya.voice.SpeechPriority
import com.example.drishya.voice.SpeechQueue
import com.example.drishya.voice.Utterance
import com.example.drishya.voice.VoiceLog
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Legacy priority classes, kept so existing call sites compile unchanged. New code should
 * use [SpeechPriority] directly, which distinguishes the lanes this app actually has.
 */
enum class SpeechClass(val priority: Int) {
    EMERGENCY(3),
    INSTRUCTION(2),
    PROGRESS(1),
    CHATTER(0);

    fun toPriority(): SpeechPriority = when (this) {
        EMERGENCY -> SpeechPriority.SAFETY
        INSTRUCTION -> SpeechPriority.DIRECT_ANSWER
        PROGRESS -> SpeechPriority.NAVIGATION
        CHATTER -> SpeechPriority.AMBIENT
    }
}

/**
 * The one and only way this app makes speech.
 *
 * ── What was wrong ──
 *
 * There was no queue. Every request ended in `engine.speak(text, QUEUE_FLUSH, ...)`, so an
 * equal-or-higher priority message TRUNCATED whatever was playing, and a lower one was
 * discarded unheard. Since nearly every message used the same class, two in a row meant the
 * first was cut off mid-word. Whether a user heard a complete sentence depended on network
 * timing: "Looking for Apollo Pharmacy" was guillotined by "Going to Apollo Pharmacy, 450
 * metres away" the moment the Places call returned. That is the whole of "it speaks
 * responses in the wrong order", "it starts one response then switches", and "it announces
 * only part of a location".
 *
 * Worse, speech requested while the microphone was open was DROPPED — so the answer to a
 * command could be destroyed by the very act of listening for the command.
 *
 * ── What happens now ──
 *
 * Requests go into a [SpeechQueue] ordered by priority then arrival. Exactly one utterance
 * is ever handed to the engine; the next starts when that one genuinely finishes. Nothing is
 * truncated unless a caller explicitly interrupts, and nothing is lost except by the expiry
 * each message declares for itself — a stale obstacle warning drops silently, a direct
 * answer waits.
 */
class SpeakerManager(context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null

    @Volatile
    private var isInitialized = false

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val speechAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAudioAttributes)
            .build()

    @Volatile
    private var holdsAudioFocus = false

    @Volatile
    private var activeLocale: Locale = ENGLISH_LOCALE
    private var warnedMissingHindi = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val utteranceCounter = AtomicLong(0)

    private val queue = SpeechQueue()

    /** The utterance currently in the engine, if any. */
    @Volatile
    private var active: Utterance? = null

    /**
     * Priority of whatever is being spoken right now, or null if silent.
     *
     * Exposed so the listening loop can decide whether a sentence is worth staying deaf
     * for. The mic cannot open while the app talks (the passive session mutes the very
     * stream speech plays on), so every spoken word is a window in which the wake word
     * goes unheard — and object commentary is not worth that window.
     */
    val speakingPriority: SpeechPriority?
        get() = active?.priority

    @Volatile
    private var activeId: String? = null

    /**
     * The utterance already retried once, so a broken message can't loop forever.
     *
     * Tracked by IDENTITY, not by utterance id: a retry goes back through [speakNow], which
     * mints a FRESH id. Keying the guard on the id meant it never matched on the second
     * failure — every retry looked like a first attempt, so a message the engine refuses to
     * speak was re-submitted forever, and because a synchronous `engine.speak` failure
     * completes inline that recursion could also overflow the stack. The utterance object is
     * the thing being retried, so it is what the guard has to remember.
     */
    @Volatile
    private var retriedUtterance: Utterance? = null

    /**
     * The last message that carried information, kept verbatim for "repeat".
     *
     * "Repeat" used to re-read the current navigation instruction, which is a different
     * sentence from whatever was last said — ask "how far?", then "repeat", and you got a
     * different answer. Someone asking for a repeat is telling you they missed it; replying
     * with something else is the one answer guaranteed to be wrong.
     */
    @Volatile
    var lastSpoken: String? = null
        private set

    init {
        tts = TextToSpeech(context.applicationContext, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val result = setEngineLanguage(ENGLISH_LOCALE)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                Log.e(TAG, "US English is not supported or missing data on this device")
            } else {
                // Every callback hops to the main thread: the queue, the active utterance
                // and the handler callbacks are all main-thread state, and TTS engines
                // deliver these from their own threads.
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post { completeUtterance(utteranceId, failed = false) }
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        mainHandler.post { completeUtterance(utteranceId, failed = false) }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { completeUtterance(utteranceId, failed = true) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        mainHandler.post { completeUtterance(utteranceId, failed = true) }
                    }
                })
                isInitialized = true
                Log.d(TAG, "TTS engine initialized")
            }
        } else {
            Log.e(TAG, "TTS initialization failed with status: $status")
        }
        // Anything requested before the engine was ready is already sitting in the queue.
        mainHandler.post { pump() }
    }

    // ── Public API ──────────────────────────────────────────────────────────────────

    /** Legacy entry point. [flush] = true maps to a direct answer, false to route guidance. */
    @JvmOverloads
    fun speak(text: String, flush: Boolean = true, onDone: (() -> Unit)? = null) {
        speak(text, if (flush) SpeechClass.INSTRUCTION else SpeechClass.PROGRESS, onDone)
    }

    fun speak(text: String, klass: SpeechClass, onDone: (() -> Unit)? = null) {
        enqueue(Utterance(text = text, priority = klass.toPriority(), onDone = onDone))
    }

    /** The ordinary lane: queued in priority order, spoken when its turn comes. */
    fun speak(
        text: String,
        priority: SpeechPriority,
        dedupeKey: String? = null,
        onDone: (() -> Unit)? = null
    ) {
        enqueue(Utterance(text = text, priority = priority, dedupeKey = dedupeKey, onDone = onDone))
    }

    /** Safety lane: jumps the queue, interrupts, and expires quickly if it can't be said now. */
    fun speakHighPriority(text: String, onDone: (() -> Unit)? = null) {
        enqueue(
            Utterance(
                text = text,
                priority = SpeechPriority.SAFETY,
                interrupts = true,
                onDone = onDone
            )
        )
    }

    /**
     * Cuts off whatever is playing and says [text] instead. For the user's own commands:
     * they have stopped listening to the old sentence the moment they started speaking, so
     * finishing it is both pointless and in the way.
     */
    fun interruptAndSpeak(
        text: String,
        priority: SpeechPriority = SpeechPriority.DIRECT_ANSWER,
        ttlMs: Long = priority.defaultTtlMs,
        onDone: (() -> Unit)? = null
    ) {
        enqueue(
            Utterance(text = text, priority = priority, ttlMs = ttlMs, interrupts = true, onDone = onDone)
        )
    }

    /** Explicitly the polite lane: never interrupts, drops itself if it goes stale. */
    fun queueSpeech(
        text: String,
        priority: SpeechPriority = SpeechPriority.AMBIENT,
        ttlMs: Long = priority.defaultTtlMs,
        dedupeKey: String? = null
    ) {
        enqueue(
            Utterance(text = text, priority = priority, ttlMs = ttlMs, dedupeKey = dedupeKey)
        )
    }

    /** Kept for existing callers; the queue now provides this behaviour natively. */
    fun speakWhenQuiet(
        text: String,
        klass: SpeechClass = SpeechClass.CHATTER,
        ttlMs: Long = 4000L
    ) {
        queueSpeech(text, klass.toPriority(), ttlMs, dedupeKey = text)
    }

    /**
     * Says the last informative message again, verbatim. Returns false when there is
     * nothing to repeat, so the caller can say so rather than falling silent.
     */
    fun repeatLastSpeech(): Boolean {
        val text = lastSpoken ?: return false
        interruptAndSpeak(text, SpeechPriority.DIRECT_ANSWER)
        return true
    }

    /**
     * Silences everything, immediately. Used by "stop" and by cancellation: requirement is
     * that nothing keeps talking after the user has cancelled, which means the backlog goes
     * too — not just the sentence in flight.
     */
    fun cancelSpeech() {
        mainHandler.post {
            val dropped = queue.clear()
            VoiceLog.record(VoiceLog.Stage.INTERRUPT, "cancelSpeech dropped $dropped queued")
            stopEngineAndClearActive()
            releaseFocusIfIdle()
        }
    }

    /**
     * Drops anything still QUEUED under [key], leaving the current utterance alone. For
     * messages overtaken by events — a "still working on it" that must not be delivered
     * after the result it was apologising for.
     */
    fun cancelQueuedByKey(key: String) {
        mainHandler.post { queue.removeByKey(key) }
    }

    /**
     * Barge-in used right before the microphone opens: stops the sentence in flight and
     * discards the commentary behind it, but leaves safety messages queued.
     */
    fun stopSpeaking() {
        mainHandler.post {
            val dropped = queue.dropBelow(SpeechPriority.SAFETY)
            VoiceLog.record(VoiceLog.Stage.INTERRUPT, "barge-in dropped $dropped queued")
            stopEngineAndClearActive()
            releaseFocusIfIdle()
        }
    }

    fun destroy() {
        Log.d(TAG, "Releasing SpeakerManager resources")
        mainHandler.removeCallbacks(watchdog)
        mainHandler.removeCallbacks(pumpRetry)
        queue.clear()
        tts?.stop()
        tts?.shutdown()
        tts = null
        isInitialized = false
        active = null
        activeId = null
        DrishyaState.setTtsSpeaking(false)
        releaseFocus()
    }

    // ── Internals ───────────────────────────────────────────────────────────────────

    private fun enqueue(utterance: Utterance) {
        mainHandler.post {
            if (com.example.drishya.voice.SpeechQueue.mayInterrupt(active?.priority, utterance)) {
                // Interrupting requests are the user's, a hazard's, or a turn that is due
                // now. Stop the current sentence first so the new one is not queued behind
                // the thing it exists to replace — unless what's playing outranks it (a
                // hazard warning is never cut off by a turn instruction or a reply).
                val cut = active
                val resumed = cut?.let {
                    com.example.drishya.voice.SpeechQueue.resumeAfterInterruption(it, utterance)
                }
                // A resumed answer carries the cut one's follow-up; it must not run twice.
                stopEngineAndClearActive(runStrandedOnDone = resumed == null)
                if (resumed != null) {
                    queue.offer(resumed, System.currentTimeMillis())
                    VoiceLog.record(
                        VoiceLog.Stage.INTERRUPT,
                        "${cut.priority.name} cut by hazard; will finish after: ${cut.text.take(40)}"
                    )
                }
            }
            val admission = queue.offer(utterance, System.currentTimeMillis())
            VoiceLog.record(
                VoiceLog.Stage.SPEAK,
                "${utterance.priority.name} $admission: ${utterance.text.take(60)}"
            )
            if (admission == com.example.drishya.voice.Admission.DROPPED_IDENTICAL ||
                admission == com.example.drishya.voice.Admission.DROPPED_OVERFLOW
            ) {
                // Never leave a chained action stranded because its speech was deduped.
                utterance.onDone?.let { mainHandler.post(it) }
                return@post
            }
            pump()
        }
    }

    /** Starts the next utterance if the channel is free and allowed to be used. */
    private fun pump() {
        if (active != null) return

        val engine = tts
        if (engine == null || !isInitialized) {
            // Engine not ready (or gone). Leave everything queued and try again shortly;
            // TTL still applies, so nothing waits forever.
            if (!queue.isEmpty()) schedulePumpRetry()
            return
        }

        val now = System.currentTimeMillis()
        val head = queue.peek(now) ?: run {
            releaseFocusIfIdle()
            return
        }

        // Mic gate. While the recogniser is capturing a command, the app must not talk over
        // the user — but the message is HELD, not destroyed. Dropping it here was why an
        // answer could vanish entirely. Safety is the one thing that still breaks through.
        if (DrishyaState.isVoiceCaptureActive && head.priority != SpeechPriority.SAFETY) {
            schedulePumpRetry()
            return
        }

        val utterance = queue.poll(now) ?: return
        speakNow(utterance)
    }

    private fun speakNow(utterance: Utterance) {
        val engine = tts ?: return
        val id = "drishya_tts_${utteranceCounter.incrementAndGet()}"
        active = utterance
        activeId = id

        DrishyaState.setTtsSpeaking(true)
        // Hand the audio path back from passive listening BEFORE any sound starts: guidance
        // plays on the same stream the passive loop mutes to kill recogniser beeps, so
        // without this the user sees instructions on screen and hears nothing.
        DrishyaState.onAppAudioStarting?.invoke()
        acquireFocus()
        // Read text can come back in Hindi (Cloud Vision is given a Devanagari hint), and an
        // English voice handed Devanagari either spells it out or says nothing at all. Pick
        // the voice from the SCRIPT rather than assuming the app's language.
        // The retry of a failed utterance always uses the English voice (see textForVoice).
        val spoken = textForVoice(utterance.text, forceEnglish = retriedUtterance === utterance)

        VoiceLog.record(
            VoiceLog.Stage.SPOKEN,
            "start ${utterance.priority.name}: ${spoken.take(80)}"
        )

        // QUEUE_FLUSH is safe here precisely because this class hands the engine one
        // utterance at a time — there is never anything of ours in the engine to flush.
        val result = engine.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result != TextToSpeech.SUCCESS) {
            VoiceLog.record(VoiceLog.Stage.FAILURE, "engine.speak returned $result")
            completeUtterance(id, failed = true)
            return
        }
        armWatchdog(spoken)
    }

    /**
     * Ends the active utterance and moves on.
     *
     * A failed utterance is retried ONCE, from the beginning. Resuming a half-spoken sentence
     * is not an option worth having: the user would hear a fragment starting mid-word with no
     * way to tell it apart from a complete message.
     */
    private fun completeUtterance(utteranceId: String?, failed: Boolean) {
        if (utteranceId == null || utteranceId != activeId) return // stale callback
        mainHandler.removeCallbacks(watchdog)

        val finished = active
        active = null
        activeId = null

        if (failed && finished != null && retriedUtterance !== finished) {
            retriedUtterance = finished
            VoiceLog.record(VoiceLog.Stage.FAILURE, "retrying whole utterance: ${finished.text.take(60)}")
            speakNow(finished)
            return
        }
        if (failed && finished != null) {
            VoiceLog.record(
                VoiceLog.Stage.FAILURE,
                "dropping utterance after a failed retry: ${finished.text.take(60)}"
            )
        }
        retriedUtterance = null

        // Only remember messages worth repeating. "Repeat" should give back the turn
        // instruction or the answer, never the last stray bit of commentary.
        if (finished != null && !failed && finished.priority.rank >= SpeechPriority.OBJECT.rank) {
            lastSpoken = finished.text
        }
        // The continuation runs whether the utterance succeeded or not — a chained action
        // (opening the mic, restarting the service) must not hinge on the engine behaving.
        finished?.onDone?.let { mainHandler.post(it) }

        if (queue.isEmpty()) {
            DrishyaState.setTtsSpeaking(false)
            releaseFocus()
        }
        pump()
    }

    private fun stopEngineAndClearActive(runStrandedOnDone: Boolean = true) {
        mainHandler.removeCallbacks(watchdog)
        val stranded = active
        active = null
        activeId = null
        retriedUtterance = null
        tts?.stop()
        DrishyaState.setTtsSpeaking(false)
        // A caller waiting on this utterance still needs its continuation to run, or a
        // chained action (opening the mic, restarting the service) never happens.
        if (runStrandedOnDone) stranded?.onDone?.let { mainHandler.post(it) }
    }

    // ── Watchdog ────────────────────────────────────────────────────────────────────
    //
    // Some engines never deliver onDone. Without a backstop that wedges the queue and the
    // app goes permanently silent — the single worst failure mode for a user who has no
    // screen to fall back on.

    private val watchdog = Runnable {
        val id = activeId ?: return@Runnable
        VoiceLog.record(VoiceLog.Stage.FAILURE, "TTS watchdog fired; advancing queue")
        completeUtterance(id, failed = false)
    }

    private fun armWatchdog(text: String) {
        val estimate = (WATCHDOG_BASE_MS + text.length * WATCHDOG_PER_CHAR_MS)
            .coerceAtMost(WATCHDOG_MAX_MS)
        mainHandler.postDelayed(watchdog, estimate)
    }

    private val pumpRetry = Runnable { pump() }

    private fun schedulePumpRetry() {
        mainHandler.removeCallbacks(pumpRetry)
        mainHandler.postDelayed(pumpRetry, PUMP_RETRY_MS)
    }

    // ── Audio focus ─────────────────────────────────────────────────────────────────
    //
    // Held across the whole queue rather than per utterance: requesting and abandoning
    // between consecutive messages made other audio (and TalkBack) duck in and out
    // repeatedly through what the user experiences as one announcement.

    private fun acquireFocus() {
        if (holdsAudioFocus) return
        audioManager.requestAudioFocus(focusRequest)
        holdsAudioFocus = true
    }

    private fun releaseFocusIfIdle() {
        if (active == null && queue.isEmpty()) releaseFocus()
    }

    private fun releaseFocus() {
        if (!holdsAudioFocus) return
        audioManager.abandonAudioFocusRequest(focusRequest)
        holdsAudioFocus = false
    }

    // ── Voice selection ─────────────────────────────────────────────────────────────

    /**
     * Picks the voice for [text] and returns what that voice should actually say.
     *
     * Mostly-Hindi text gets the Hindi voice. Anything else — including an English label
     * with a Hindi word on it — gets the English voice with the Devanagari removed, because
     * the English voice can't pronounce it and switching the whole sentence to Hindi went
     * silent when no Hindi voice was installed (field log). [forceEnglish] is the retry
     * after a Hindi attempt failed: never fail the same way twice.
     */
    private fun textForVoice(text: String, forceEnglish: Boolean): String {
        val spokenText = com.example.drishya.vision.SpokenText
        if (!forceEnglish && spokenText.mostlyDevanagari(text) && useLocale(HINDI_LOCALE)) return text
        useLocale(ENGLISH_LOCALE)
        if (!spokenText.containsDevanagari(text)) return text
        return spokenText.withoutDevanagari(text).ifBlank {
            "This text is in Hindi, and this phone doesn't have a Hindi voice installed."
        }
    }

    private fun useLocale(locale: Locale): Boolean {
        if (locale == activeLocale) return true
        if (setEngineLanguage(locale) >= 0) {
            activeLocale = locale
            return true
        }
        if (locale == HINDI_LOCALE && !warnedMissingHindi) {
            warnedMissingHindi = true
            Log.w(TAG, "No Hindi voice installed — reading Hindi text with the English voice")
        }
        return false
    }

    private fun setEngineLanguage(locale: Locale): Int =
        tts?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED

    private companion object {
        const val TAG = "SpeakerManager"

        /** The app's original voice. */
        val ENGLISH_LOCALE: Locale = Locale.US
        val HINDI_LOCALE: Locale = Locale("hi", "IN")

        const val WATCHDOG_BASE_MS = 1_500L
        const val WATCHDOG_PER_CHAR_MS = 90L
        const val WATCHDOG_MAX_MS = 30_000L

        /** How often the pump re-checks while blocked by the mic or an unready engine. */
        const val PUMP_RETRY_MS = 120L
    }
}
