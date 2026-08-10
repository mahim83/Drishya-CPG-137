package com.example.drishya.announce

import com.example.drishya.vision.DetectionResult
import com.example.drishya.vision.FaceSighting
import kotlin.math.abs

/**
 * One hazard as the announcer sees it RIGHT NOW, with everything derived that the raw
 * detector frame doesn't carry: whether it sits in the walking corridor, how fast it is
 * closing, and how long until contact at the current closing rate.
 */
data class HazardSnapshot(
    val label: String,
    val distanceM: Float,
    /** Normalized horizontal position: -1 = left frame edge, 0 = center, +1 = right. */
    val horizontalOffset: Float,
    /** True when the object sits inside the central walking corridor of the frame. */
    val inPath: Boolean,
    /** Meters/second the gap is shrinking; 0 when unknown or not closing. */
    val closingSpeedMps: Float,
    /** Seconds until contact at the current closing rate; +∞ when not closing. */
    val timeToContactS: Float
)

/**
 * The shared whiteboard between the sensors and the announcer.
 *
 * Detectors and the step sensor WRITE facts here ("chair, 1.2 m, slightly left",
 * "step taken"); they no longer trigger speech themselves. The [AnnouncerPolicy]
 * READS a consolidated snapshot once a second and decides what — if anything — is
 * worth saying. Splitting observation from announcement is the entire fix for the
 * "three subsystems talking over each other" problem.
 *
 * Pure Kotlin (injectable clock, no Android types beyond the vision data classes),
 * so policy behavior is testable on the JVM like the router.
 */
class WorldModel(private val clock: () -> Long = { System.currentTimeMillis() }) {

    /** Distance history for one obstacle label. YOLO has no cross-frame track ids, so
     * label identity is the stable key ("the chair" vs "the person"). */
    private class ObstacleTrack {
        val samples = ArrayDeque<Pair<Long, Float>>() // (timestampMs, distanceM)
        var horizontalOffset = 0f
    }

    private val obstacles = HashMap<String, ObstacleTrack>()

    @Volatile
    private var lastStepAtMs = 0L

    private var faces: List<FaceSighting> = emptyList()
    private var facesAtMs = 0L

    // ── Writers (called from sensor callbacks, any thread) ──

    @Synchronized
    fun noteObstacle(detection: DetectionResult) {
        val now = clock()
        val track = obstacles.getOrPut(detection.label) { ObstacleTrack() }
        track.samples.addLast(now to detection.relativeDistance)
        track.horizontalOffset = detection.horizontalOffset
        while (track.samples.isNotEmpty() && now - track.samples.first().first > HISTORY_MS) {
            track.samples.removeFirst()
        }
    }

    @Synchronized
    fun noteFaces(sightings: List<FaceSighting>) {
        faces = sightings
        facesAtMs = clock()
    }

    /** Called on every verified stride — walking is inferred from step recency. */
    fun noteStep() {
        lastStepAtMs = clock()
    }

    // ── Readers (announcer policy) ──

    /** True while the user is actively walking (a stride landed within the window). */
    fun isMoving(nowMs: Long = clock()): Boolean = nowMs - lastStepAtMs < MOVING_WINDOW_MS

    /** Fresh face sightings; stale ones read as "no one there". */
    @Synchronized
    fun faces(nowMs: Long = clock()): List<FaceSighting> =
        if (nowMs - facesAtMs < FACES_FRESH_MS) faces else emptyList()

    /** True when a RECOGNIZED (named) face is currently fresh — used to keep the generic
     * "person ahead" hazard quiet while the face lane is already naming that human. */
    fun namedFaceFresh(nowMs: Long = clock()): Boolean =
        faces(nowMs).any { it.name != null }

    /**
     * Current hazards with derived closing speed and time-to-contact. Tracks that
     * haven't been re-detected recently are dropped — an object no longer in view
     * must not keep generating alerts.
     */
    @Synchronized
    fun hazards(nowMs: Long = clock()): List<HazardSnapshot> {
        obstacles.entries.removeAll { (_, t) ->
            t.samples.isEmpty() || nowMs - t.samples.last().first > STALE_MS
        }
        return obstacles.map { (label, track) ->
            val newest = track.samples.last()
            val oldest = track.samples.first()
            val spanS = (newest.first - oldest.first) / 1000f
            // Endpoint slope over the retained window. Requires a minimum span so a
            // single noisy pair can't fabricate a huge closing speed.
            val closing = if (spanS >= MIN_SPEED_SPAN_S) {
                ((oldest.second - newest.second) / spanS).coerceAtLeast(0f)
            } else 0f
            val ttc = if (closing > MIN_CLOSING_MPS) newest.second / closing
            else Float.POSITIVE_INFINITY
            HazardSnapshot(
                label = label,
                distanceM = newest.second,
                horizontalOffset = track.horizontalOffset,
                inPath = abs(track.horizontalOffset) <= IN_PATH_OFFSET,
                closingSpeedMps = closing,
                timeToContactS = ttc
            )
        }
    }

    @Synchronized
    fun clear() {
        obstacles.clear()
        faces = emptyList()
        facesAtMs = 0L
        lastStepAtMs = 0L
    }

    companion object {
        /** How much distance history is kept per label for the closing-speed estimate. */
        private const val HISTORY_MS = 3000L

        /** A label unseen for this long is gone (walked past it, or it moved away). */
        private const val STALE_MS = 2500L

        /** Steps land at most ~2s apart even at a slow walk; longer means standing. */
        private const val MOVING_WINDOW_MS = 2500L

        private const val FACES_FRESH_MS = 6000L

        /** Central corridor: middle ~third of the frame either side of center. */
        private const val IN_PATH_OFFSET = 0.35f

        /** Below these, the closing-speed estimate is treated as noise. */
        private const val MIN_SPEED_SPAN_S = 0.6f
        private const val MIN_CLOSING_MPS = 0.15f
    }
}
