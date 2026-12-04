package com.example.drishya.announce

import com.example.drishya.vision.FaceSighting

/**
 * The ONE voice in charge of proactive speech.
 *
 * Detectors write facts into [WorldModel]; this policy is ticked about once a second and
 * returns at most one thing to announce — or nothing, which is the most common and most
 * correct answer. It replaces the previous arrangement where obstacle alerts, face
 * announcements and navigation each enforced only their own cooldowns, so a cluttered
 * room could produce a near-continuous stream of individually-"allowed" utterances.
 *
 * Decision order (first match wins, one speech decision per tick):
 *  1. EMERGENCY — an in-path hazard whose time-to-contact is short. Always spoken.
 *  2. Named face — someone the user knows is here. High value, but never urgent:
 *     delivered on the deferred wait-for-quiet lane so it cannot cut off guidance.
 *  3. Ambient scene (idle + walking only) — one calm, aggregated mention of what's
 *     in the walking path. While NAVIGATING this tier is replaced by a soft earcon:
 *     route instructions own the voice, presence is signalled without words.
 *  4. Unknown approaching person — long cooldown, deferred.
 *
 * Standing still and not navigating ⇒ hazard speech is suppressed entirely: nothing is
 * getting closer, and a static scene repeated aloud is noise, not assistance.
 *
 * Pure Kotlin with an injectable clock — the entire "when does the app talk" behavior
 * is unit-testable on the JVM.
 */
class AnnouncerPolicy(
    private val world: WorldModel,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    /** What the service should do this tick. At most one per tick carries text. */
    data class Decision(
        val text: String,
        /** Hazard earcon + EMERGENCY speech + brief suppression of routine guidance. */
        val urgent: Boolean = false,
        /** Deliver on the wait-for-quiet lane (never interrupts, expires if stale). */
        val deferrable: Boolean = false,
        val ttlMs: Long = 0L,
        /** Soft presence blip, no words (in-path obstacle noted while navigating). */
        val softEarcon: Boolean = false,
        /** Optional telemetry entry: type to description. */
        val log: Pair<String, String>? = null
    )

    // ── Cooldown state (all timestamps ms) ──
    private var lastEmergencyAt = 0L
    private var lastHazardSpeechAt = 0L
    private var lastSoftEarconAt = 0L
    private val faceAnnouncedAt = HashMap<String, Long>()
    private val faceAnnouncedTrack = HashMap<String, Int>()
    private var unknownFaceAt = 0L

    /** What we last SAID about a label, and when we last SAW it. */
    private class Mentioned(var distanceM: Float, var atMs: Long)

    private val mentioned = HashMap<String, Mentioned>()
    private val lastSeenAt = HashMap<String, Long>()

    /**
     * User-facing off switch for obstacle speech ("stop object alerts"). Faces and route
     * guidance are unaffected — this silences the object lane only.
     */
    @Volatile
    var obstacleAlertsEnabled: Boolean = true

    /**
     * Calm, unrequested naming of what's in the walking path when no route is running
     * ("Chair right in front of you"). OFF by default.
     *
     * It was on, and the field log showed what it cost: a phone held at a desk named a
     * chair, a laptop and a TV within 30 seconds, and every sentence shut the microphone
     * for ~2.5 s — the "I have to say Hey Drishya many times" report. The user asks
     * instead ("what's in front of me" → full scene description). Emergencies are not
     * affected by this switch; "turn on object alerts" opts back in to the commentary.
     */
    @Volatile
    var ambientNamingEnabled: Boolean = false

    /**
     * [navigating]: a route is active — guidance owns the voice.
     * [simulationDemo]: Simulator-tab mode; mock obstacles have no real geometry or
     * motion history, so path/movement gating is bypassed to keep the demo audible.
     */
    fun tick(navigating: Boolean, simulationDemo: Boolean = false): Decision? {
        val now = clock()
        val moving = world.isMoving(now) || simulationDemo
        val hazards = world.hazards(now)
        val namedFaceFresh = world.namedFaceFresh(now)

        ageSightings(hazards, now)

        val hazardsAllowed = obstacleAlertsEnabled || simulationDemo

        // 1 ── Emergency: about to make contact with something in the path.
        //
        // ── A stricter bar while a route is running ──
        //
        // This tier speaks at SAFETY, which cuts a turn instruction off mid-word. That is
        // right for something genuinely about to be walked into, and wrong for the ordinary
        // near-misses of walking down a real corridor — doorframes, furniture edges, a
        // person stepping past — which cross the idle thresholds constantly. Guidance was
        // being interrupted by things the user was already safely navigating around.
        //
        // So while navigating the bar rises: less time to contact, and closer. The tier
        // still fires, still interrupts, and still wins over everything — it just stops
        // treating "briefly within 0.9 m" as an emergency when the app is mid-instruction.
        val ttcBar = if (navigating) TTC_URGENT_NAVIGATING_S else TTC_URGENT_S
        val nearBar = if (navigating) IMMEDIATE_DISTANCE_NAVIGATING_M else IMMEDIATE_DISTANCE_M
        val threat = hazards
            .filter { it.inPath || simulationDemo }
            .filter { !isSuppressedPerson(it, namedFaceFresh) }
            .filter {
                it.timeToContactS < ttcBar ||
                    // Near AND getting nearer. "Moving" alone can't be trusted: the step
                    // detector counts hand movement as walking, and this condition fired
                    // SAFETY for a laptop 0.3 m away on a desk (ttc = ∞).
                    (moving && it.distanceM < nearBar && it.closingSpeedMps > 0f) ||
                    (simulationDemo && it.distanceM < SIM_ALERT_DISTANCE_M)
            }
            // Saying it again changes nothing unless it got materially closer.
            .filter { simulationDemo || isNewInformation(it) }
            .minByOrNull { it.distanceM }
        // Gated by the EMERGENCY floor, not the ambient one. Sharing the 8-second floor
        // meant a calm "chair two meters ahead" muzzled a genuine imminent collision for
        // the next eight seconds — the tier documented above as "always spoken" was the
        // one most easily suppressed, and by the least important thing the app says. The
        // in-path, time-to-contact and isNewInformation filters already prevent chatter
        // here; this floor only stops the same instant being re-reported.
        if (hazardsAllowed && threat != null &&
            now - lastEmergencyAt > EMERGENCY_SPEECH_FLOOR_MS
        ) {
            noteMentioned(threat, now)
            lastEmergencyAt = now
            return Decision(
                text = describeHazard(threat),
                urgent = true,
                log = "OBSTACLE_ALERT" to
                    "%s at %.1f m (ttc=%.1fs)".format(threat.label, threat.distanceM, threat.timeToContactS)
            )
        }

        // 2 ── Named faces: worth a sentence in any mode, but always deferrable.
        faceDecision(now)?.let { return it }

        // 3 ── Non-urgent in-path presence. Held entirely for a beat after any emergency:
        // the user just heard about the danger — a presence blip or scene mention about
        // (usually) the same object right after is pure redundancy.
        val present = hazards
            .filter { it.inPath && it.distanceM < AMBIENT_RANGE_M }
            .filterNot { isSuppressedPerson(it, namedFaceFresh) }
            .sortedBy { it.distanceM }
        // ── Why "moving" is required on a route, but not off one ──
        //
        // While NAVIGATING, movement is the signal that presence matters: guidance owns
        // the voice, and something beside a stationary user is not about to be walked
        // into. Standing still there should stay quiet.
        //
        // OFF a route there is no such signal, and requiring one got the intent backwards.
        // Someone not navigating who holds the camera on an object is ASKING what it is —
        // pointing is the request, the same request "what is in front of me" makes out
        // loud — and the app answered by saying nothing, while the on-screen chip it
        // cannot be seen by named the thing perfectly well. Identification is the whole
        // point of the vision lane when no route is running, so it no longer waits for a
        // step that is never coming.
        //
        // This does not make it chatty: inPath still restricts it to the middle of the
        // frame (so the object must be deliberately pointed at), and isNewInformation
        // below still names each thing once until it is materially closer or has been out
        // of view — a room full of furniture is named once, not narrated.
        val presenceGateOpen = if (navigating) moving else true
        if (hazardsAllowed && present.isNotEmpty() && presenceGateOpen &&
            now - lastEmergencyAt > POST_EMERGENCY_QUIET_MS
        ) {
            if (navigating) {
                // Guidance owns the voice — acknowledge presence with a soft blip only.
                if (now - lastSoftEarconAt > SOFT_EARCON_COOLDOWN_MS) {
                    lastSoftEarconAt = now
                    return Decision(text = "", softEarcon = true)
                }
            } else if (ambientNamingEnabled || simulationDemo) {
                // Only objects the user has not already been told about. A room whose
                // furniture hasn't moved produces NOTHING, however long they walk around
                // in it — that is the difference between assistance and nagging.
                val fresh = present.filter { isNewInformation(it) }
                if (fresh.isNotEmpty() && now - lastHazardSpeechAt > HAZARD_SPEECH_FLOOR_MS) {
                    val nearest = fresh.first()
                    fresh.forEach { noteMentioned(it, now) }
                    // One aggregated sentence, not one per object — "chair… table… bag…"
                    // over ten seconds was exactly the overwhelm being fixed.
                    val text = if (fresh.size == 1) {
                        describeHazard(nearest)
                    } else {
                        "Several objects ahead. ${describeHazard(nearest)}"
                    }
                    return Decision(text = text, deferrable = true, ttlMs = AMBIENT_TTL_MS)
                }
            }
        }

        // 4 ── Stranger walking up to the user.
        // On a route, or with commentary opted in. Off a route at a desk it was nearly
        // always the user's own face, and the sentence shut the microphone (field log).
        val unknownApproaching = world.faces(now).any { it.name == null && it.approaching }
        if (unknownApproaching && (navigating || ambientNamingEnabled) &&
            now - unknownFaceAt > UNKNOWN_FACE_COOLDOWN_MS
        ) {
            unknownFaceAt = now
            return Decision(
                text = "Someone I don't recognize is approaching.",
                deferrable = true,
                ttlMs = FACE_TTL_MS
            )
        }

        return null
    }

    /**
     * Forgets what we said about anything that has been out of view long enough to count
     * as gone. Walking back into a room after a minute makes its furniture news again;
     * a detector dropping the couch for two frames does not.
     */
    private fun ageSightings(hazards: List<HazardSnapshot>, now: Long) {
        for (h in hazards) {
            val awayMs = now - (lastSeenAt[h.label] ?: 0L)
            if (awayMs > REAPPEAR_GAP_MS) mentioned.remove(h.label)
            lastSeenAt[h.label] = now
        }
        lastSeenAt.entries.removeAll { now - it.value > FORGET_MS }
        mentioned.entries.removeAll { now - it.value.atMs > FORGET_MS }
    }

    /**
     * The rule that ends the repetition: an object is only worth saying out loud if the
     * user has not been told about it, or if it has come materially closer since they
     * were. Time alone never re-authorizes speech — a stationary couch stayed "newly
     * announceable" every few seconds under the old per-label cooldown, and with several
     * labels in view that produced an alert every few seconds indefinitely.
     */
    private fun isNewInformation(h: HazardSnapshot): Boolean {
        val prev = mentioned[h.label] ?: return true
        return prev.distanceM - h.distanceM >= REANNOUNCE_CLOSER_M
    }

    private fun noteMentioned(h: HazardSnapshot, now: Long) {
        mentioned[h.label] = Mentioned(h.distanceM, now)
        lastHazardSpeechAt = now
    }

    /**
     * People are the face lane's job whenever a recognized face is fresh: "Rahul is
     * coming toward you" beats "person ahead", and hearing both about the same human
     * is noise. Only a genuinely imminent collision overrides the suppression.
     */
    private fun isSuppressedPerson(hazard: HazardSnapshot, namedFaceFresh: Boolean): Boolean {
        if (!hazard.label.equals("person", ignoreCase = true)) return false
        return namedFaceFresh && hazard.timeToContactS >= TTC_PERSON_OVERRIDE_S
    }

    /** Same cooldown/reappearance rules the service used to apply, now policy-owned. */
    private fun faceDecision(now: Long): Decision? {
        for (s in world.faces(now)) {
            val name = s.name ?: continue
            val last = faceAnnouncedAt[name] ?: 0L
            val lastTrack = faceAnnouncedTrack[name]
            val isNewAppearance = s.trackId != -1 && lastTrack != null && lastTrack != s.trackId
            val gap = now - last
            if (gap > FACE_COOLDOWN_MS || (isNewAppearance && gap > FACE_REAPPEAR_GAP_MS)) {
                faceAnnouncedAt[name] = now
                faceAnnouncedTrack[name] = s.trackId
                val line = if (s.approaching) "$name is coming toward you." else "$name is nearby."
                return Decision(
                    text = line,
                    deferrable = true,
                    ttlMs = FACE_TTL_MS,
                    log = "FACE_RECOGNITION" to
                        "Recognized $name at %.1f m (approaching=${s.approaching})".format(s.distanceM)
                )
            }
        }
        return null
    }

    /** Natural hazard phrasing with distance: "Chair one meter ahead." */
    private fun describeHazard(h: HazardSnapshot): String {
        val label = h.label.replaceFirstChar { it.uppercase() }
        // Rounded once, then worded: 1.3 m used to fall through to "%.0f meters" and come out
        // as "Person 1 meters ahead" (field log, Dec 2026).
        val metres = kotlin.math.round(h.distanceM).toInt()
        val distancePhrase = when {
            h.distanceM <= 0.8f -> "right in front of you"
            metres <= 1 -> "one meter ahead"
            else -> "$metres meters ahead"
        }
        return "$label $distancePhrase."
    }

    fun reset() {
        mentioned.clear()
        lastSeenAt.clear()
        lastEmergencyAt = 0L
        lastHazardSpeechAt = 0L
        lastSoftEarconAt = 0L
        faceAnnouncedAt.clear()
        faceAnnouncedTrack.clear()
        unknownFaceAt = 0L
    }

    companion object {
        /** Contact this close (seconds) is an emergency regardless of anything else. */
        private const val TTC_URGENT_S = 2.5f

        /**
         * Time-to-contact bar while a route is running. Lower than [TTC_URGENT_S] because
         * firing here cuts a turn instruction off mid-word, and guidance the user is
         * actively following is worth more than a warning about something they are already
         * walking around.
         */
        private const val TTC_URGENT_NAVIGATING_S = 1.6f

        /** Walking with something this close in the path is urgent even if the
         * closing-speed estimate hasn't converged yet. */
        private const val IMMEDIATE_DISTANCE_M = 0.9f

        /**
         * Contact distance while navigating. A corridor walked normally puts things inside
         * 0.9 m all the time — doorframes, furniture edges, someone passing — so at the
         * idle bar this tier interrupted guidance almost continuously indoors.
         */
        private const val IMMEDIATE_DISTANCE_NAVIGATING_M = 0.6f

        /** Simulator obstacles have no motion history; alert on plain distance. */
        private const val SIM_ALERT_DISTANCE_M = 1.6f

        /** An imminent person collision breaks through named-face suppression. */
        private const val TTC_PERSON_OVERRIDE_S = 1.2f

        /**
         * Hard floor between any two spoken obstacle alerts, whatever their labels. The
         * old per-label cooldown let distinct labels interleave — couch, chair, TV, couch
         * again — into a near-continuous stream, so the floor is global rather than
         * per-object.
         *
         * 8 seconds was the original value and was too heavy a hammer for that job: this
         * floor gates ANY new hazard, not repeats of one already spoken — the anti-nag
         * behaviour for a genuinely stationary object is [isNewInformation]'s job, not
         * this floor's. So pointing at object A and, moments later, a genuinely different
         * object B, made B wait out whatever remained of A's 8-second window before being
         * announced — reported as "pointed the camera at a suitcase, moved on, and it
         * only announced after I'd already put it down". Lowered to roughly one spoken
         * sentence's length: still enough to stop true machine-gun interleaving, no
         * longer long enough to make a single new object feel unresponsive.
         */
        private const val HAZARD_SPEECH_FLOOR_MS = 2_500L

        /**
         * Floor between two EMERGENCY alerts. Much shorter than the ambient floor, because
         * this tier only fires for something in the walking path that is about to be walked
         * into, and holding that back to keep the app quiet is the wrong trade — the whole
         * reason it interrupts is that the alternative is a collision. Long enough that a
         * single hazard cannot machine-gun; short enough that a second, different one
         * appearing right after is still announced in time to matter.
         */
        private const val EMERGENCY_SPEECH_FLOOR_MS = 3_000L

        /**
         * How much closer an already-announced object must get before it is worth
         * repeating. Roughly "you have halved the gap since I told you".
         */
        private const val REANNOUNCE_CLOSER_M = 1.0f

        /**
         * Out of view at least this long ⇒ mentioning it again is genuinely useful.
         *
         * Was 45 s, on the reasoning that "a detector dropping the couch for two frames"
         * must not re-authorize speech. But WorldModel already guarantees that: a label
         * only leaves its tracking list after STALE_MS (2.5 s) without a detection, so a
         * brief dropout never reaches this gap at all — the object stays continuously
         * "seen" and this timer never starts. By the time this value is consulted, the
         * thing has genuinely been out of view for seconds.
         *
         * So 45 s was guarding against a case that could not happen, while creating a real
         * one: look away from an object and back a few seconds later and it stays silent,
         * because [isNewInformation] only re-authorizes on distance. Reported as "first
         * time it speaks, then it never speaks of the suitcase again".
         */
        private const val REAPPEAR_GAP_MS = 15_000L

        /** Drop bookkeeping for anything not seen in a while, so the maps stay small. */
        private const val FORGET_MS = 10 * 60_000L

        /** Presence tier stays quiet this long after an emergency alert. */
        private const val POST_EMERGENCY_QUIET_MS = 6_000L

        /** Idle-walking scene mentions: how far out they reach. */
        private const val AMBIENT_RANGE_M = 2.5f
        private const val AMBIENT_TTL_MS = 4_000L

        /** While navigating, in-path presence is one blip at most this often. */
        private const val SOFT_EARCON_COOLDOWN_MS = 8_000L

        private const val FACE_COOLDOWN_MS = 20_000L
        /**
         * A known person who leaves view and comes back is named again after this long. It
         * was 5 s, and the face tracker hands out a NEW track id whenever it loses a face for
         * a moment (the phone moves), so a person who never left was named twice in 7 s —
         * "Shantanu is nearby" back to back (field log, Dec 2026).
         */
        private const val FACE_REAPPEAR_GAP_MS = 15_000L
        private const val FACE_TTL_MS = 4_000L
        private const val UNKNOWN_FACE_COOLDOWN_MS = 180_000L
    }
}
