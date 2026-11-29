package com.example.drishya.speech

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.example.drishya.voice.ConversationState
import com.example.drishya.voice.IntentClassifier
import com.example.drishya.voice.VoiceLog

/**
 * Owns the microphone and turns what it hears into a command token.
 *
 * Classification itself now lives in [IntentClassifier], which is pure Kotlin and therefore
 * testable — this class needs a Context for its AudioManager, which is why the old tests kept
 * their own copies of the patterns and drifted out of sync with the real ones.
 *
 * Result tokens delivered to the callback:
 *  - a command/destination token, optionally carrying a payload (see IntentClassifier)
 *  - NO_INPUT: nothing intelligible was heard
 *  - SPEECH_ERROR: the recognition service itself failed
 *  - UNKNOWN: speech was recognised but matched nothing
 *  - NO_WAKE_WORD: heard, but not addressed to Drishya — ignore silently
 *  - WAKE_WORD_ONLY: "Hey Drishya" with no clear command — acknowledge and listen
 *  - SUPERSEDED / CANCELLED: this session was replaced or stood down
 */
class VoiceIntentManager(private val context: Context) {

    /**
     * Set while a map recording is running: mapping commands skip the wake word, and
     * endpointing is tightened because these commands are short and spoken deliberately.
     */
    @Volatile
    var mappingMode: Boolean = false

    /**
     * What the conversation is doing. Lets a bare place name be read as an ANSWER when a
     * question is open, instead of falling off the end of the keyword table as UNKNOWN.
     */
    @Volatile
    var conversationState: ConversationState = ConversationState.IDLE

    /**
     * Resolves spoken text against the ACTIVE indoor map's room names, so destinations from
     * ingested maps are reachable by voice without being in the fixed vocabulary.
     */
    @Volatile
    var destinationResolver: ((String) -> String?)? = null

    /**
     * Fired the instant a session starts/stops capturing audio. The hands-free loop and the
     * TTS mic gate both key off this rather than juggling shared state themselves.
     */
    @Volatile
    var onListeningStateChanged: ((Boolean) -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var activeCallback: ((String) -> Unit)? = null
    private var isListening = false

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // The system recogniser plays tones when listening starts AND stops. For a single tap
    // that's fine, but the always-on loop re-arms every few seconds, turning them into
    // nonstop beeping. Android exposes no way to disable them, so passive sessions mute the
    // streams they play on — and the mute is HELD across sessions, because un-muting at each
    // session end let the STOP tone escape right after.
    //
    // Verified on the field OnePlus (dumpsys audio): the tone plays on the STREAM_MUSIC alias
    // group. NOTIFICATION is included because some builds route it there. NEVER mute
    // STREAM_SYSTEM — on OnePlus/Oppo it is aliased to STREAM_RING, and an earlier attempt
    // silently disabled the user's incoming-call ringer.
    private val beepStreams = intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION)

    /**
     * Mutes the tone streams, re-applying if the mute has drifted.
     *
     * The state is read from the AudioManager each time rather than cached. Anything else on
     * the phone can unmute these streams underneath us — most reliably the user's own
     * volume-down press. The old version early-returned on a cached flag, so once the real
     * mute was lost it was never re-applied and every tone escaped from then on: a beep every
     * few seconds for the rest of the session, which is exactly what was reported.
     */
    fun muteRecognizerBeep() {
        for (stream in beepStreams) {
            try {
                if (!audioManager.isStreamMute(stream)) {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not mute stream $stream: ${e.message}")
            }
        }
    }

    fun unmuteRecognizerBeep() {
        for (stream in beepStreams) {
            try {
                if (audioManager.isStreamMute(stream)) {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not unmute stream $stream: ${e.message}")
            }
        }
    }

    // ── Partial-result fast path ────────────────────────────────────────────────────

    /**
     * Set while WE are tearing a session down on purpose, so the ERROR_CLIENT the recogniser
     * reports back is read as a cancellation rather than a fault.
     */
    @Volatile
    private var cancelRequested = false

    private var lastPartialText: String = ""
    private var partialRequireWakeWord = false

    /**
     * The wake word on its own, answered without waiting out the recogniser.
     *
     * "Hey Drishya" with no command is the ONE utterance the ordinary fast path below
     * refuses (see its WAKE_WORD_ONLY guard), because the wake word is also the PREFIX of
     * every spoken command — firing at 400 ms would cut off someone still saying "…take
     * me to the washroom". So it fell through to the recogniser's own 900 ms silence
     * timeout plus finalisation, which is exactly the case the user notices: calling the
     * app by name and waiting for it to answer.
     *
     * The settle timer is the discriminator, not a guess: it only fires when the
     * transcription has STOPPED CHANGING. Someone mid-sentence keeps changing it and
     * keeps resetting it. A longer window than the normal fast path is used anyway, so a
     * speaker who pauses for breath between the name and the command is not interrupted.
     */
    private val wakeSettleRunnable = Runnable {
        val text = lastPartialText
        if (text.isBlank() || activeCallback == null) return@Runnable
        if (resolve(text, partialRequireWakeWord) != "WAKE_WORD_ONLY") return@Runnable

        VoiceLog.record(VoiceLog.Stage.HEARD, "settled wake word \"$text\"")
        cancelRequested = true
        speechRecognizer?.cancel()
        isListening = false
        deliverResult("WAKE_WORD_ONLY")
    }

    /**
     * Fires once a partial transcription has stopped changing. If it already resolves to a
     * real command the session ends early, skipping the recogniser's own silence timeout.
     */
    private val partialSettleRunnable = Runnable {
        val text = lastPartialText
        if (text.isBlank() || activeCallback == null) return@Runnable
        val token = resolve(text, partialRequireWakeWord)
        if (token in IntentClassifier.UNRESOLVED_TOKENS || token == "WAKE_WORD_ONLY") return@Runnable
        if (!isSafeToActOnPartial(token)) return@Runnable

        VoiceLog.record(VoiceLog.Stage.HEARD, "settled partial \"$text\" -> $token")
        // Cancel rather than stop: cancelling is silent, and the result is already known.
        cancelRequested = true
        speechRecognizer?.cancel()
        isListening = false
        deliverResult(token)
    }

    /**
     * Whether a token is safe to act on from a HALF-SPOKEN utterance.
     *
     * The settle timer proves the words stopped changing; it cannot prove the sentence is
     * finished. Two kinds of token are unsafe however long they sit still:
     *
     *  1. [IntentClassifier.NAVIGATE_NO_TARGET] means "you asked to travel but haven't said
     *     where" — which is exactly what every destination request looks like in the moment
     *     before the destination arrives. Acting on it cut users off mid-sentence: "Hey
     *     Drishya, take me to…" was answered with "Where would you like to go?" while they
     *     were still saying "classroom". Reported from the field, and the one token where
     *     firing early is guaranteed wrong rather than merely risky.
     *
     *  2. A place query carries a FREE-FORM name with no known end. "Take me to Connaught"
     *     parses perfectly while the user is still saying "Connaught Place", and a truncated
     *     destination sends somebody walking to the wrong place — the most expensive mistake
     *     this app can make. Waiting out the recogniser costs half a second on a request that
     *     is about to make a network round trip anyway.
     *
     * Everything else maps to a CLOSED vocabulary, where the words are known and complete the
     * moment they match. Marks stay on the fast path deliberately: a mistyped room name is
     * fixed by saying it again, and marking had to be quick to be usable at all.
     */
    private fun isSafeToActOnPartial(token: String): Boolean =
        token != IntentClassifier.NAVIGATE_NO_TARGET &&
            !token.startsWith(IntentClassifier.PLACE_QUERY_PREFIX) &&
            // A question is free-form too: "who won the match" settles before "…yesterday".
            !token.startsWith(IntentClassifier.ASK_PREFIX)

    // Watchdog: if the recogniser never delivers a result or error (a known Android failure
    // mode), force-recover so the app doesn't stay deaf until restart.
    private val watchdogRunnable = Runnable {
        VoiceLog.record(VoiceLog.Stage.FAILURE, "recognition watchdog fired; recovering")
        speechRecognizer?.cancel()
        recreateRecognizer()
        isListening = false
        deliverResult("NO_INPUT")
    }

    init {
        runOnMainThread { createRecognizer() }
    }

    private fun createRecognizer() {
        if (SpeechRecognizer.isRecognitionAvailable(context)) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context)
        } else {
            Log.e(TAG, "Speech recognition is not available on this device")
        }
    }

    /**
     * The system SpeechRecognizer can get permanently stuck reporting ERROR_RECOGNIZER_BUSY
     * or ERROR_CLIENT after a failed session; destroying and recreating it is the only
     * reliable recovery, otherwise every later attempt silently does nothing.
     */
    private fun recreateRecognizer() {
        speechRecognizer?.destroy()
        speechRecognizer = null
        createRecognizer()
    }

    /**
     * Rebuilds the recogniser from outside, for the loop's failure back-off.
     *
     * A run of errors usually means the system recogniser is wedged, and no amount of
     * waiting un-wedges it — only a rebuild does. Exposed so the back-off can spend its
     * time fixing the mic instead of merely being deaf for a while.
     */
    fun resetRecognizer() {
        runOnMainThread {
            mainHandler.removeCallbacks(watchdogRunnable)
            mainHandler.removeCallbacks(partialSettleRunnable)
            mainHandler.removeCallbacks(wakeSettleRunnable)
            isListening = false
            activeCallback = null
            cancelRequested = false
            recreateRecognizer()
        }
    }

    private var sessionStartedAt = 0L
    private var lastSessionEndedAt = 0L
    private fun sinceStart(): Long = android.os.SystemClock.elapsedRealtime() - sessionStartedAt

    /** Delivers a result exactly once per listening session. */
    private fun deliverResult(token: String) {
        val callback = activeCallback ?: return
        lastSessionEndedAt = android.os.SystemClock.elapsedRealtime()
        VoiceLog.record(VoiceLog.Stage.WAKE, "session closed +${sinceStart()}ms -> $token")
        activeCallback = null
        isListening = false
        mainHandler.removeCallbacks(watchdogRunnable)
        mainHandler.removeCallbacks(partialSettleRunnable)
            mainHandler.removeCallbacks(wakeSettleRunnable)
        // NOTE: deliberately NOT un-muting here — the recogniser's STOP tone plays right
        // after, and restoring the stream first let it beep at every passive session end.
        // The service releases the mute at the real boundaries.
        //
        // The mic is now closed — release the gate BEFORE running the callback, so any
        // spoken response the callback triggers isn't held by a stale "still listening".
        onListeningStateChanged?.invoke(false)
        callback(token)
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    /** Applies the current conversational context to one recognised phrase. */
    private fun resolve(text: String, requireWakeWord: Boolean): String =
        IntentClassifier.resolveToken(
            rawText = text,
            requireWakeWord = requireWakeWord,
            mappingMode = mappingMode,
            followUpOpen = conversationState.acceptsFollowUp,
            state = conversationState,
            destinationResolver = destinationResolver
        )

    /**
     * Starts listening. [suppressBeep] mutes the recogniser's start tone for this session —
     * used by the always-on loop's passive re-arms. [requireWakeWord] gates the result on
     * hearing "Drishya"; command captures do not set it, because the trigger was the signal.
     */
    fun startListening(
        suppressBeep: Boolean = false,
        requireWakeWord: Boolean = false,
        callback: (String) -> Unit
    ) {
        runOnMainThread {
            if (isListening) {
                // A re-trigger means "it didn't hear me — try again NOW". The old session's
                // callback must still fire or the suspended loop hangs forever.
                Log.w(TAG, "Restarting active listening session on request")
                mainHandler.removeCallbacks(watchdogRunnable)
                cancelRequested = true
                speechRecognizer?.cancel()
                isListening = false
                val staleCallback = activeCallback
                activeCallback = null
                staleCallback?.invoke("SUPERSEDED")
            }

            activeCallback = callback
            cancelRequested = false
            lastPartialText = ""
            partialRequireWakeWord = requireWakeWord
            mainHandler.removeCallbacks(partialSettleRunnable)
            mainHandler.removeCallbacks(wakeSettleRunnable)

            val recognizer = speechRecognizer
            if (recognizer == null) {
                Log.e(TAG, "SpeechRecognizer not initialized or unavailable")
                deliverResult("SPEECH_ERROR")
                return@runOnMainThread
            }

            val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                // ── Teach the recogniser the name ──
                // Field log: six one-second utterances in a row, mic open and speech
                // detected, every one returned "no match" — "Drishya" is not a dictionary
                // word, and said on its own the recogniser could not write it down at all.
                // Android 13+ lets an app bias recognition toward given phrases.
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, BIASING_PHRASES)
                }
                // en-IN, not en-US: Google ships a dedicated Indian-English acoustic model,
                // and against the US one this user's speech came back transcribed as Hindi,
                // so commands never matched anything.
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, RECOGNIZER_LOCALE)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, RECOGNIZER_LOCALE)
                // Deliberately NOT setting EXTRA_PREFER_OFFLINE. Forcing online recognition
                // put a network round trip inside a loop that re-arms every few seconds, in
                // an app whose whole point is working in corridors and stairwells.
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_ALTERNATIVES)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                val silenceMs = if (mappingMode) MAPPING_SILENCE_MS else DEFAULT_SILENCE_MS
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                // ── Timing trace (diagnostic) ──
                // Where a spoken "Hey Drishya" goes missing: before the mic was ready, while
                // a session was busy with other speech, or in the gap between sessions.
                override fun onReadyForSpeech(params: Bundle?) {
                    VoiceLog.record(VoiceLog.Stage.WAKE, "mic ready +${sinceStart()}ms (wake=$requireWakeWord)")
                }
                override fun onBeginningOfSpeech() {
                    VoiceLog.record(VoiceLog.Stage.WAKE, "speech began +${sinceStart()}ms")
                }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    VoiceLog.record(VoiceLog.Stage.WAKE, "speech ended +${sinceStart()}ms")
                }

                override fun onError(error: Int) {
                    isListening = false

                    // ── A cancel we asked for is not a failure ──
                    //
                    // Cancelling reports ERROR_CLIENT, which was being treated as a broken
                    // recogniser: destroy and recreate it, and count it toward the loop's
                    // error backoff. Since the service cancels the passive session every
                    // time the app starts speaking, that fired on EVERY announcement — the
                    // recogniser was rebuilt constantly and after three the mic went deaf
                    // for four seconds. Field logs showed a steady stream of
                    // "client side error" doing exactly this.
                    if (cancelRequested) {
                        cancelRequested = false
                        VoiceLog.record(VoiceLog.Stage.HEARD, "session cancelled as requested")
                        deliverResult("CANCELLED")
                        return
                    }

                    VoiceLog.record(VoiceLog.Stage.FAILURE, "recogniser: ${errorName(error)}")

                    // A genuinely busy/client-errored recogniser stays broken until recreated.
                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT
                    ) {
                        recreateRecognizer()
                    }

                    deliverResult(
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "NO_INPUT"
                            else -> "SPEECH_ERROR"
                        }
                    )
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?: arrayListOf()
                    VoiceLog.record(
                        VoiceLog.Stage.HEARD,
                        "wake=$requireWakeWord alternatives: ${matches.joinToString(" | ")}"
                    )

                    // Take the first alternative that resolves to something real. A phrase
                    // the top hypothesis garbled is frequently intact in the second.
                    var token = resolve(matches.firstOrNull().orEmpty(), requireWakeWord)
                    if (token in IntentClassifier.UNRESOLVED_TOKENS) {
                        for (alternative in matches.drop(1)) {
                            val alt = resolve(alternative, requireWakeWord)
                            if (alt !in IntentClassifier.UNRESOLVED_TOKENS) {
                                VoiceLog.record(
                                    VoiceLog.Stage.INTENT,
                                    "matched alternative \"$alternative\" -> $alt"
                                )
                                token = alt
                                break
                            }
                        }
                    }
                    VoiceLog.record(VoiceLog.Stage.INTENT, "resolved: $token")
                    deliverResult(token)
                }

                /**
                 * ── The fast path ──
                 *
                 * The recogniser streams partial transcriptions while the user is still
                 * talking, then waits out a silence timeout before declaring the utterance
                 * finished. That timeout is dead air: for "washroom" — three quarters of a
                 * second of speech — the app used to sit silent for another second before
                 * reacting, which is most of what "it feels slow" actually was.
                 *
                 * A partial that already resolves to a real command is acted on without
                 * waiting. The guard is that the text must have STOPPED CHANGING for
                 * [PARTIAL_SETTLE_MS]: "stop" is still changing while someone is part-way
                 * through "stop mapping", so a prefix cannot fire the wrong command.
                 */
                override fun onPartialResults(partialResults: Bundle?) {
                    if (activeCallback == null) return
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isEmpty() || text == lastPartialText) return

                    lastPartialText = text
                    mainHandler.removeCallbacks(partialSettleRunnable)
                    mainHandler.removeCallbacks(wakeSettleRunnable)
                    mainHandler.postDelayed(partialSettleRunnable, PARTIAL_SETTLE_MS)
                    mainHandler.postDelayed(wakeSettleRunnable, WAKE_SETTLE_MS)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            isListening = true
            // Passive sessions acquire (or keep) the mute BEFORE the mic opens so the start
            // tone is swallowed; a command session releases it so its tone is audible as the
            // "speak now" confirmation.
            // Only mute if the app is not mid-sentence. The beep-suppression mute lands on
            // the very stream guidance plays on, so muting here would cut the app off in the
            // middle of its own announcement.
            if (suppressBeep && !com.example.drishya.core.DrishyaState.isTtsSpeaking) {
                muteRecognizerBeep()
            } else if (!suppressBeep) {
                unmuteRecognizerBeep()
            }
            onListeningStateChanged?.invoke(true)
            sessionStartedAt = android.os.SystemClock.elapsedRealtime()
            val gap = if (lastSessionEndedAt > 0) sessionStartedAt - lastSessionEndedAt else -1
            VoiceLog.record(VoiceLog.Stage.WAKE, "mic opening (deaf gap since last session ${gap}ms)")
            recognizer.startListening(recognizerIntent)
            mainHandler.postDelayed(watchdogRunnable, WATCHDOG_TIMEOUT_MS)
        }
    }

    fun stopListening() {
        runOnMainThread {
            mainHandler.removeCallbacks(watchdogRunnable)
            mainHandler.removeCallbacks(partialSettleRunnable)
            mainHandler.removeCallbacks(wakeSettleRunnable)
            if (isListening) {
                cancelRequested = true
                speechRecognizer?.cancel()
            }
            // A caller suspended awaiting this session's result MUST still get one, or it
            // hangs forever. deliverResult also releases the mic gate.
            if (activeCallback != null) deliverResult("CANCELLED") else isListening = false
        }
    }

    fun destroy() {
        runOnMainThread {
            mainHandler.removeCallbacks(watchdogRunnable)
            mainHandler.removeCallbacks(partialSettleRunnable)
            mainHandler.removeCallbacks(wakeSettleRunnable)
            unmuteRecognizerBeep() // never leave a stream muted behind us
            speechRecognizer?.destroy()
            speechRecognizer = null
            activeCallback = null
            isListening = false
        }
    }

    // ── Delegating shims ────────────────────────────────────────────────────────────
    // Kept so existing callers and the UI keep working; the logic lives in IntentClassifier.

    fun classify(text: String): String = IntentClassifier.classify(text, destinationResolver)

    fun containsWakeWord(text: String): Boolean = IntentClassifier.containsWakeWord(text)

    fun stripWakeWord(text: String): String = IntentClassifier.stripWakeWord(text)

    private fun errorName(errorCode: Int): String = when (errorCode) {
        SpeechRecognizer.ERROR_AUDIO -> "audio recording error"
        SpeechRecognizer.ERROR_CLIENT -> "client side error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "insufficient permissions"
        SpeechRecognizer.ERROR_NETWORK -> "network error"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout"
        SpeechRecognizer.ERROR_NO_MATCH -> "no match"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recogniser busy"
        SpeechRecognizer.ERROR_SERVER -> "server error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no speech input"
        else -> "unknown error ($errorCode)"
    }

    companion object {
        private const val TAG = "VoiceIntentManager"

        // Payload prefixes live in IntentClassifier; these aliases keep existing call sites
        // in the service and UI compiling against the name they already use.
        const val PLACE_QUERY_PREFIX = IntentClassifier.PLACE_QUERY_PREFIX
        const val MARK_PLACE_PREFIX = IntentClassifier.MARK_PLACE_PREFIX
        const val PICK_RESULT_PREFIX = IntentClassifier.PICK_RESULT_PREFIX

        private const val WATCHDOG_TIMEOUT_MS = 12_000L

        /** Phrases the recogniser is nudged toward (EXTRA_BIASING_STRINGS, Android 13+). */
        private val BIASING_PHRASES = arrayListOf(
            "Drishya", "Hey Drishya", "Hi Drishya", "Ok Drishya",
            "take me to", "where am I", "what is in front of me", "describe the scene",
            "read this", "how far", "next turn", "stop navigation", "repeat"
        )

        /** Indian English: the model that actually matches this user's speech. */
        private const val RECOGNIZER_LOCALE = "en-IN"

        /** Hypotheses requested per session (see onResults). */
        private const val MAX_ALTERNATIVES = 5

        /** How long the recogniser waits for more speech before returning a result. */
        private const val DEFAULT_SILENCE_MS = 900L

        /**
         * How long a partial must stay unchanged before it is acted on. Short enough to beat
         * the recogniser's own endpointing by a clear margin, long enough that a prefix
         * ("stop") cannot fire while a longer command ("stop mapping") is still being said.
         */
        private const val PARTIAL_SETTLE_MS = 400L

        /**
         * Silence after a bare wake word before answering it. Longer than the ordinary
         * fast path because the wake word prefixes every command: this window is what
         * separates "Hey Drishya" (waiting for an answer) from a pause for breath in
         * "Hey Drishya … take me to the washroom".
         */
        private const val WAKE_SETTLE_MS = 700L

        /** Mapping commands are short and deliberate; the extra wait is pure latency. */
        private const val MAPPING_SILENCE_MS = 700L
    }
}
