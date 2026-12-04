package com.example.drishya.announce

import com.example.drishya.vision.DetectionResult
import com.example.drishya.vision.FaceSighting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins down WHEN the app is allowed to talk — the entire overwhelm fix lives in these
 * rules, so they are locked by test rather than by hoping nobody retunes a constant.
 */
class AnnouncerPolicyTest {

    // Starts well past every cooldown constant: cooldown state initializes to 0, so a
    // clock starting AT 0 would read as "everything alerted just now" and block all
    // first announcements — an artifact real wall-clock time can never produce.
    private var now = 1_000_000L
    private val world = WorldModel { now }
    private val policy = AnnouncerPolicy(world) { now }

    private fun obstacle(label: String, distance: Float, offset: Float = 0f) =
        DetectionResult(label = label, confidence = 0.9f, relativeDistance = distance, horizontalOffset = offset)

    private fun namedFace(name: String = "Rahul", approaching: Boolean = false, trackId: Int = 1) =
        FaceSighting(name, 0.92f, 2.0f, approaching, trackId)

    /** Advances time and reports a closing obstacle so TTC becomes computable. */
    private fun closingObstacle(label: String, from: Float, to: Float, spanMs: Long = 1000L) {
        world.noteObstacle(obstacle(label, from))
        now += spanMs
        world.noteObstacle(obstacle(label, to))
    }

    // ── Quiet by default: off a route the app answers questions, it doesn't narrate ──

    @Test
    fun `by default, pointing the camera at things off a route says nothing`() {
        // Field log: phone held at a desk, nobody speaking — "Chair right in front of you",
        // "Laptop…", "Tv…" within 30 s, and every one of them shut the microphone, which is
        // why "Hey Drishya" had to be said several times. The user asks ("what's in front of
        // me") instead; the commentary is opt-in.
        world.noteObstacle(obstacle("chair", 1.2f))
        assertNull(policy.tick(navigating = false))
        world.noteStep()
        world.noteObstacle(obstacle("tv", 1.5f))
        assertNull(policy.tick(navigating = false))
    }

    @Test
    fun `a close object that is not getting closer is not an emergency, even if steps were counted`() {
        // Field log: "[OBSTACLE_ALERT] laptop at 0.3 m (ttc=Infinitys)", spoken as SAFETY.
        // The step detector counts hand movement as walking, so "moving and within 0.9 m"
        // fired for a laptop on the desk in front of the user. Nearness alone is not danger;
        // getting nearer is.
        world.noteStep()
        world.noteObstacle(obstacle("laptop", 0.3f))
        now += 500L
        world.noteObstacle(obstacle("laptop", 0.3f))
        assertNull(policy.tick(navigating = false))
    }

    @Test
    fun `walking into something close is still an emergency`() {
        world.noteStep()
        closingObstacle("pole", 1.4f, 0.8f, spanMs = 1_000L) // 0.6 m/s closing, 0.8 m away
        val decision = policy.tick(navigating = false)
        assertNotNull(decision)
        assertTrue(decision!!.urgent)
    }

    // ── Standing still means silence ON A ROUTE; off one, pointing is asking ──

    @Test
    fun `stationary while navigating - nearby obstacle is not spoken`() {
        // On a route, guidance owns the voice and something beside a stationary user is
        // not about to be walked into. Movement is what makes presence worth saying.
        world.noteObstacle(obstacle("chair", 1.2f))
        assertNull(policy.tick(navigating = true))
    }

    @Test
    fun `with commentary on, stationary and idle - holding the camera on something names it`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        // Off a route there is no movement signal to wait for, and requiring one had the
        // intent backwards: someone holding the camera on an object is ASKING what it is.
        // The app used to answer with silence while the on-screen chip — which its blind
        // user cannot see — named the object perfectly well.
        world.noteObstacle(obstacle("chair", 1.2f))
        val decision = policy.tick(navigating = false)
        assertNotNull(decision)
        assertTrue(decision!!.text.startsWith("Chair"))
    }

    @Test
    fun `naming what is in front does not become narration`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        // The relaxed gate must not turn into chatter: an object already named stays
        // silent until it is materially closer or has been out of view.
        world.noteObstacle(obstacle("chair", 1.2f))
        assertNotNull(policy.tick(navigating = false))
        now += 5_000L
        world.noteObstacle(obstacle("chair", 1.2f))
        assertNull("an unmoved object must not be re-announced", policy.tick(navigating = false))
    }

    @Test
    fun `stationary but something closing fast is still an emergency`() {
        // The user stands still; a person walks straight at them. No steps taken,
        // but TTC is short — this must break through the stationary silence.
        closingObstacle("person", 3.0f, 1.5f) // 1.5 m/s → ttc 1.0s
        val decision = policy.tick(navigating = false)
        assertNotNull(decision)
        assertTrue(decision!!.urgent)
        assertTrue(decision.text.startsWith("Person"))
    }

    // ── Walking, not navigating: one calm aggregated mention ──

    @Test
    fun `walking idle - in-path obstacle produces one deferrable ambient mention`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        world.noteStep()
        world.noteObstacle(obstacle("chair", 1.2f))
        val decision = policy.tick(navigating = false)
        assertNotNull(decision)
        assertFalse(decision!!.urgent)
        assertTrue(decision.deferrable)
        assertTrue(decision.text.startsWith("Chair"))

        // Immediately after: cooldown holds, no chatter stream.
        world.noteObstacle(obstacle("chair", 1.1f))
        assertNull(policy.tick(navigating = false))
    }

    @Test
    fun `walking idle - multiple objects aggregate into one sentence`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        world.noteStep()
        world.noteObstacle(obstacle("chair", 1.0f))
        world.noteObstacle(obstacle("dining table", 2.0f))
        val decision = policy.tick(navigating = false)
        assertNotNull(decision)
        assertTrue(decision!!.text.startsWith("Several objects ahead."))
        assertTrue(decision.text.contains("Chair")) // nearest is the one described
    }

    @Test
    fun `side obstacle is not mentioned at all`() {
        world.noteStep()
        world.noteObstacle(obstacle("chair", 1.2f, offset = 0.8f))
        assertNull(policy.tick(navigating = false))
    }

    // ── Navigating: guidance owns the voice ──

    @Test
    fun `navigating - non-urgent in-path obstacle becomes a soft earcon not words`() {
        world.noteStep()
        world.noteObstacle(obstacle("chair", 1.2f))
        val decision = policy.tick(navigating = true)
        assertNotNull(decision)
        assertTrue(decision!!.softEarcon)
        assertEquals("", decision.text)

        // Earcon has its own cooldown too.
        assertNull(policy.tick(navigating = true))
    }

    @Test
    fun `navigating - imminent collision is spoken as emergency`() {
        world.noteStep()
        closingObstacle("chair", 2.0f, 1.0f) // ttc 1.0s
        val decision = policy.tick(navigating = true)
        assertNotNull(decision)
        assertTrue(decision!!.urgent)

        // Same label re-alerting is throttled.
        world.noteObstacle(obstacle("chair", 0.9f))
        assertNull(policy.tick(navigating = true))
    }

    @Test
    fun `a calm scene mention does not muzzle an imminent collision behind it`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        // The ambient tier and the emergency tier used to share one 8-second floor, so the
        // least important thing the app says could silence the most important one. Someone
        // told about a chair and then stepping into a pole must hear about the pole.
        world.noteStep()
        world.noteObstacle(obstacle("chair", 2.0f))
        val ambient = policy.tick(navigating = false)
        assertNotNull("Expected the calm scene mention first", ambient)
        assertFalse(ambient!!.urgent)

        now += 2_000 // still well inside the ambient floor
        world.noteStep()
        closingObstacle("pole", 2.0f, 0.8f) // a different, genuinely closing hazard
        val emergency = policy.tick(navigating = false)
        assertNotNull("An imminent collision must not wait out the ambient floor", emergency)
        assertTrue(emergency!!.urgent)
        assertTrue(emergency.text.startsWith("Pole"))
    }

    @Test
    fun `emergencies still keep their own floor so one hazard cannot machine-gun`() {
        world.noteStep()
        closingObstacle("pole", 2.0f, 0.8f)
        assertTrue(policy.tick(navigating = false)!!.urgent)

        // A second, closer hazard moments later is held by the emergency floor.
        now += 1_000
        world.noteStep()
        closingObstacle("bollard", 2.0f, 0.7f)
        assertNull(policy.tick(navigating = false))
    }

    // ── Faces ──

    @Test
    fun `named face announced once then respects cooldown`() {
        world.noteFaces(listOf(namedFace()))
        val first = policy.tick(navigating = false)
        assertNotNull(first)
        assertTrue(first!!.deferrable)
        assertTrue(first.text.contains("Rahul"))

        now += 6000L
        world.noteFaces(listOf(namedFace()))
        assertNull(policy.tick(navigating = false)) // same track, inside 20s
    }

    @Test
    fun `named face re-announced when they left and came back`() {
        world.noteFaces(listOf(namedFace(trackId = 1)))
        assertNotNull(policy.tick(navigating = false))

        now += 16_000L // past reappear gap, inside main cooldown
        world.noteFaces(listOf(namedFace(trackId = 2))) // NEW track = re-entered view
        val again = policy.tick(navigating = false)
        assertNotNull(again)
        assertTrue(again!!.text.contains("Rahul"))
    }

    @Test
    fun `a face the tracker briefly lost is not named again seconds later`() {
        // Field log: "Shantanu is nearby" twice in 7 s — the phone moved, the tracker gave the
        // same face a new id, and a 5 s re-appear gap let it through.
        world.noteFaces(listOf(namedFace(trackId = 1)))
        assertNotNull(policy.tick(navigating = false))

        now += 7_000L
        world.noteFaces(listOf(namedFace(trackId = 2)))
        assertNull(policy.tick(navigating = false))
    }

    @Test
    fun `generic person hazard suppressed while a named face is fresh`() {
        world.noteStep()
        world.noteFaces(listOf(namedFace()))
        policy.tick(navigating = false) // consumes the face announcement

        world.noteObstacle(obstacle("person", 1.2f))
        // The person obstacle must NOT be spoken — the face lane already covers them.
        assertNull(policy.tick(navigating = false))
    }

    @Test
    fun `unknown approaching person mentioned with long cooldown`() {
        world.noteFaces(listOf(FaceSighting(null, 0.5f, 2.0f, approaching = true, trackId = 3)))
        val decision = policy.tick(navigating = true)
        assertNotNull(decision)
        assertTrue(decision!!.deferrable)
        assertTrue(decision.text.contains("don't recognize"))

        now += 60_000L
        world.noteFaces(listOf(FaceSighting(null, 0.5f, 2.0f, approaching = true, trackId = 4)))
        assertNull(policy.tick(navigating = true)) // 3-minute cooldown holds
    }

    @Test
    fun `an unknown face at a desk off a route is not announced by default`() {
        // Field log: "Someone I don't recognize is approaching." with the phone on a desk —
        // almost certainly the user's own face — and it shut the microphone like any other
        // sentence. Off a route it is opt-in commentary; on a route it still speaks.
        world.noteFaces(listOf(FaceSighting(null, 0.5f, 2.0f, approaching = true, trackId = 3)))
        assertNull(policy.tick(navigating = false))
    }

    // ── Simulator demo mode ──

    @Test
    fun `simulation mode bypasses movement gating so demos stay audible`() {
        // Mock obstacle, user "standing still" at a desk testing the SIM tab.
        world.noteObstacle(obstacle("person", 0.8f))
        val decision = policy.tick(navigating = false, simulationDemo = true)
        assertNotNull(decision)
        assertTrue(decision!!.urgent)
    }

    // ── No repetition: the field complaint was "it speaks again and again" ──

    /** Walks around an unchanged room for [seconds], counting everything spoken. */
    private fun walkAround(seconds: Int, vararg furniture: Pair<String, Float>): Int {
        var spoken = 0
        repeat(seconds) {
            world.noteStep()
            furniture.forEach { (label, d) -> world.noteObstacle(obstacle(label, d)) }
            policy.tick(navigating = false)?.let { if (it.text.isNotEmpty()) spoken++ }
            now += 1000L
        }
        return spoken
    }

    @Test
    fun `a room full of furniture is announced once, not on a loop`() {
        // The exact field failure: several labels in view let per-label cooldowns
        // interleave into a stream of alerts that never stopped.
        val spoken = walkAround(
            120,
            "couch" to 1.5f, "chair" to 1.8f, "tv" to 2.0f, "dining table" to 2.2f
        )
        assertTrue("expected at most one mention in two minutes, got $spoken", spoken <= 1)
    }

    @Test
    fun `an unchanged obstacle is never repeated however long you stand near it`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        world.noteStep()
        world.noteObstacle(obstacle("couch", 1.4f))
        assertNotNull(policy.tick(navigating = false))

        // Five minutes of the same couch at the same distance.
        repeat(300) {
            now += 1000L
            world.noteStep()
            world.noteObstacle(obstacle("couch", 1.4f))
            assertNull("couch was re-announced with nothing changed", policy.tick(navigating = false))
        }
    }

    @Test
    fun `an obstacle getting materially closer IS worth repeating`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        world.noteStep()
        world.noteObstacle(obstacle("couch", 2.4f)) // inside the ambient range
        assertNotNull(policy.tick(navigating = false))

        now += 10_000L
        world.noteStep()
        world.noteObstacle(obstacle("couch", 1.2f)) // 1.2 m closer
        val second = policy.tick(navigating = false)
        assertNotNull("closing on a known obstacle must still warn", second)
        assertTrue(second!!.text.startsWith("Couch"))
    }

    @Test
    fun `leaving a room and coming back makes it worth mentioning again`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        world.noteStep()
        world.noteObstacle(obstacle("couch", 1.5f))
        assertNotNull(policy.tick(navigating = false))

        // Out of sight for a minute — nothing reported at all.
        now += 60_000L
        world.noteStep()
        world.noteObstacle(obstacle("couch", 1.5f))
        assertNotNull("a re-entered room is news again", policy.tick(navigating = false))
    }

    // ── The off switch ──

    @Test
    fun `muting object alerts silences hazards but not people`() {
        policy.obstacleAlertsEnabled = false

        closingObstacle("couch", 3.0f, 1.0f) // would otherwise be an emergency
        assertNull("muted object alerts still spoke", policy.tick(navigating = false))

        world.noteFaces(listOf(namedFace("Rahul")))
        val face = policy.tick(navigating = false)
        assertNotNull("muting objects must not silence people", face)
        assertTrue(face!!.text.contains("Rahul"))
    }

    @Test
    fun `unmuting restores obstacle alerts`() {
        policy.ambientNamingEnabled = true // opt-in commentary ("turn on object alerts")
        policy.obstacleAlertsEnabled = false
        world.noteStep()
        world.noteObstacle(obstacle("chair", 1.2f))
        assertNull(policy.tick(navigating = false))

        policy.obstacleAlertsEnabled = true
        now += 1000L
        world.noteStep()
        world.noteObstacle(obstacle("chair", 1.2f))
        assertNotNull(policy.tick(navigating = false))
    }
}
