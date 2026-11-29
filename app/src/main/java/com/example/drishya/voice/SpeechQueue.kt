package com.example.drishya.voice

/**
 * Priority of a spoken message. The order is the requirement, not a preference: a person
 * walking into a bollard needs to hear about it before they hear the walking time to a
 * pharmacy, and their own command outranks anything the app decided to say on its own.
 */
enum class SpeechPriority(val rank: Int) {
    /** Imminent physical danger. Interrupts everything, expires fastest. */
    SAFETY(6),

    /** The direct answer to something the user just asked for. */
    DIRECT_ANSWER(5),

    /** Route guidance: turns, arrivals, departures. */
    NAVIGATION(4),

    /** OCR results — requested, but never worth stepping in front of a turn. */
    READING(3),

    /** Obstacle and object commentary the user did not ask for. */
    OBJECT(2),

    /** "Rahul is nearby." */
    PERSON(1),

    /** Status remarks. Always droppable. */
    AMBIENT(0);

    /**
     * How long this message stays worth saying.
     *
     * Counter-intuitively SAFETY expires FASTEST. A hazard warning is a statement about
     * where something is right now; delivered eight seconds late it is not cautious, it is
     * false — the user has already walked past, or into, whatever it described. Answers to
     * direct questions live longest because the user is standing there waiting for one.
     */
    val defaultTtlMs: Long
        get() = when (this) {
            SAFETY -> 3_000L
            DIRECT_ANSWER -> 20_000L
            NAVIGATION -> 10_000L
            READING -> 30_000L
            OBJECT -> 4_000L
            PERSON -> 6_000L
            AMBIENT -> 4_000L
        }
}

/**
 * One thing to say. Constructed COMPLETE — the text is never assembled while speaking.
 *
 * That is deliberate and is the fix for half-announced place names. The old path spoke
 * "Looking for Apollo Pharmacy" and then, when the network returned, spoke the result, which
 * flushed the first mid-word; whether the user heard a whole sentence depended on network
 * timing. A message is now either fully queued or not queued.
 */
data class Utterance(
    val text: String,
    val priority: SpeechPriority,
    /** Dropped rather than spoken if it has not STARTED within this long of being queued. */
    val ttlMs: Long = priority.defaultTtlMs,
    /**
     * Messages sharing a key are the same news. A newly queued one REPLACES the queued
     * older one instead of both being spoken — this is what stops the object lane reciting
     * "chair ahead" four times because four frames saw the same chair.
     */
    val dedupeKey: String? = null,
    /** Cancel whatever is playing rather than waiting for it. */
    val interrupts: Boolean = false,
    val onDone: (() -> Unit)? = null
) {
    /** Assigned by the queue; makes ordering within a priority strictly first-come. */
    var seq: Long = 0L
        internal set

    var queuedAtMs: Long = 0L
        internal set

    fun isExpiredAt(nowMs: Long): Boolean = nowMs - queuedAtMs >= ttlMs
}

/** What happened to an offered utterance. */
enum class Admission { ACCEPTED, REPLACED_DUPLICATE, DROPPED_IDENTICAL, DROPPED_OVERFLOW }

/**
 * The ordering brain behind all speech. Pure Kotlin, no Android, fully testable.
 *
 * The pipeline it replaces had no queue whatsoever: every request called TextToSpeech with
 * QUEUE_FLUSH, so an equal-or-higher priority message TRUNCATED the one playing and a lower
 * one was thrown away unheard. With almost everything classified the same, two messages in a
 * row meant the first was cut off — which is exactly what "it starts one response then
 * switches to another" and "it announces only part of a location" describe.
 *
 * Here nothing is truncated except by explicit interruption, and nothing is silently lost
 * except by expiry it declared for itself.
 */
class SpeechQueue(private val maxSize: Int = MAX_SIZE) {

    private val items = ArrayList<Utterance>(maxSize)
    private var sequence = 0L

    val size: Int get() = synchronized(items) { items.size }

    fun isEmpty(): Boolean = synchronized(items) { items.isEmpty() }

    /**
     * Adds [utterance], returning what became of it.
     *
     * Ordering is by priority descending, then by arrival. Same-priority messages are spoken
     * in the order they were requested, so a two-part answer never arrives backwards.
     */
    fun offer(utterance: Utterance, nowMs: Long): Admission = synchronized(items) {
        purgeExpired(nowMs)

        // Exact repeat of something already waiting: saying it twice is worse than once.
        if (items.any { it.text == utterance.text && it.priority == utterance.priority }) {
            return Admission.DROPPED_IDENTICAL
        }

        var admission = Admission.ACCEPTED
        if (utterance.dedupeKey != null) {
            val existing = items.indexOfFirst { it.dedupeKey == utterance.dedupeKey }
            if (existing >= 0) {
                items.removeAt(existing)
                admission = Admission.REPLACED_DUPLICATE
            }
        }

        utterance.seq = sequence++
        utterance.queuedAtMs = nowMs

        if (items.size >= maxSize) {
            // Full. Evict the least important thing waiting — but only if the newcomer
            // actually outranks it, otherwise the newcomer is the one that goes. A backed-up
            // queue must never be able to push out a safety message.
            //
            // Among equally unimportant messages the NEWEST is evicted: the ones already
            // waiting keep their place, so a flood of commentary cannot starve the message
            // that has been queued longest.
            val weakest = items.minWithOrNull(
                compareBy<Utterance> { it.priority.rank }.thenByDescending { it.seq }
            )
            if (weakest == null || weakest.priority.rank >= utterance.priority.rank) {
                return Admission.DROPPED_OVERFLOW
            }
            items.remove(weakest)
        }

        items.add(utterance)
        items.sortWith(compareByDescending<Utterance> { it.priority.rank }.thenBy { it.seq })
        return admission
    }

    /** Removes and returns the next thing to say, skipping anything that went stale. */
    fun poll(nowMs: Long): Utterance? = synchronized(items) {
        purgeExpired(nowMs)
        if (items.isEmpty()) null else items.removeAt(0)
    }

    fun peek(nowMs: Long): Utterance? = synchronized(items) {
        purgeExpired(nowMs)
        items.firstOrNull()
    }

    /**
     * Drops everything ranked below [floor]. Used when the user speaks: their command
     * outranks the backlog, and delivering a queue of stale commentary after answering
     * them would be indistinguishable from the app ignoring the interruption.
     */
    fun dropBelow(floor: SpeechPriority): Int = synchronized(items) {
        val before = items.size
        items.removeAll { it.priority.rank < floor.rank }
        before - items.size
    }

    fun clear(): Int = synchronized(items) {
        val n = items.size
        items.clear()
        n
    }

    /**
     * Removes anything queued under [key]. For news that has been overtaken: a queued
     * "still reading, one moment" must not be spoken AFTER the reading it was apologising
     * for has already been delivered.
     */
    fun removeByKey(key: String): Int = synchronized(items) {
        val before = items.size
        items.removeAll { it.dedupeKey == key }
        before - items.size
    }

    /** Expired items are dropped rather than spoken late; see [SpeechPriority.defaultTtlMs]. */
    private fun purgeExpired(nowMs: Long) {
        items.removeAll { it.isExpiredAt(nowMs) }
    }

    /** Snapshot for logging/diagnostics. */
    fun describe(): List<String> = synchronized(items) {
        items.map { "${it.priority.name}:${it.text.take(40)}" }
    }

    companion object {
        /** What is worth finishing after a hazard cut it off: things the user needs. */
        private val RESUMABLE = setOf(
            SpeechPriority.DIRECT_ANSWER, SpeechPriority.READING, SpeechPriority.NAVIGATION
        )

        /**
         * The utterance to say again after [by] cut off [cut], or null.
         *
         * A hazard warning is right to cut in; throwing away the answer it interrupted was
         * not (field report: an obstacle mid-answer and the answer was simply gone). Only a
         * SAFETY interruption earns a replay — when the user's own new command cut the old
         * answer, they've moved on — and only for what the user needs, never commentary.
         * The copy plays from the start (TTS can't resume mid-sentence), queued at its own
         * priority, so it follows the warning rather than racing it.
         */
        fun resumeAfterInterruption(cut: Utterance, by: Utterance): Utterance? {
            if (by.priority != SpeechPriority.SAFETY || cut.priority !in RESUMABLE) return null
            return Utterance(
                text = cut.text,
                priority = cut.priority,
                ttlMs = cut.priority.defaultTtlMs,
                dedupeKey = cut.dedupeKey,
                interrupts = false,
                onDone = cut.onDone
            )
        }

        /**
         * Whether [incoming] may cut off what is [playing] right now.
         *
         * Asking to interrupt used to cut off ANYTHING — so a turn instruction or a reply
         * could truncate a hazard warning mid-word ("Step down ah—"). Only speech at least
         * as important as what's playing may stop it; anything else waits its turn at the
         * front of the queue, which is where its priority puts it anyway.
         */
        fun mayInterrupt(playing: SpeechPriority?, incoming: Utterance): Boolean =
            incoming.interrupts && (playing == null || incoming.priority.rank >= playing.rank)

        /**
         * A backlog longer than this is not a queue, it is a monologue. If this many
         * messages are waiting the user has stopped being able to act on them anyway.
         */
        const val MAX_SIZE = 12
    }
}
