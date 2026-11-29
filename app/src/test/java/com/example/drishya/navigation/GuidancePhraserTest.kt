package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the walker actually hears. The rule throughout: relative to the walker (left, right,
 * ahead, behind), never compass points, and as few words as carry the instruction.
 */
class GuidancePhraserTest {

    private val origin = Geo.LatLng(28.6, 77.2)
    private val tolstoy = Maneuver(ManeuverType.LEFT, origin, street = "Tolstoy Marg")
    private val right = Maneuver(ManeuverType.RIGHT, origin)

    private val compassWords = Regex("""\b(north|south|east|west)\w*\b""", RegexOption.IGNORE_CASE)

    @Test
    fun `a warning gives the distance, the turn and the street`() {
        assertEquals(
            "In 35 meters, turn left onto Tolstoy Marg.",
            GuidancePhraser.say(GuidanceEvent.Prepare(tolstoy, 33.0, null))
        )
    }

    @Test
    fun `a warning for two quick turns gives both`() {
        assertEquals(
            "In 35 meters, turn left onto Tolstoy Marg, then turn right.",
            GuidancePhraser.say(GuidanceEvent.Prepare(tolstoy, 36.0, right))
        )
    }

    @Test
    fun `the call to turn is short`() {
        assertEquals("Turn left now.", GuidancePhraser.say(GuidanceEvent.Execute(tolstoy, null)))
        assertEquals(
            "Turn left now, then turn right.",
            GuidancePhraser.say(GuidanceEvent.Execute(tolstoy, right))
        )
    }

    @Test
    fun `every kind of turn has walker words`() {
        val expected = mapOf(
            ManeuverType.SLIGHT_LEFT to "Bear left now.",
            ManeuverType.SHARP_RIGHT to "Turn sharply right now.",
            ManeuverType.KEEP_LEFT to "Keep left now.",
            ManeuverType.UTURN to "Turn around now.",
            ManeuverType.ROUNDABOUT to "Go around the roundabout now."
        )
        for ((type, text) in expected) {
            assertEquals(text, GuidancePhraser.say(GuidanceEvent.Execute(Maneuver(type, origin), null)))
        }
    }

    @Test
    fun `street abbreviations are spoken in full`() {
        val m = Maneuver(ManeuverType.RIGHT, origin, street = "MG Rd")
        assertEquals(
            "In 50 meters, turn right onto MG Road.",
            GuidancePhraser.say(GuidanceEvent.Prepare(m, 50.0, null))
        )
    }

    @Test
    fun `distances are rounded to what a walker can use`() {
        assertEquals("8 meters", GuidancePhraser.distance(7.6))
        assertEquals("35 meters", GuidancePhraser.distance(33.0))
        assertEquals("90 meters", GuidancePhraser.distance(87.0))
        assertEquals("1.2 kilometers", GuidancePhraser.distance(1234.0))
    }

    @Test
    fun `arrival names the side when it is known`() {
        assertEquals(
            "You have arrived. Apollo Pharmacy is on your right.",
            GuidancePhraser.say(GuidanceEvent.Arrived(Side.RIGHT), destinationName = "Apollo Pharmacy")
        )
        assertEquals(
            "You have arrived at Apollo Pharmacy.",
            GuidancePhraser.say(GuidanceEvent.Arrived(null), destinationName = "Apollo Pharmacy")
        )
    }

    @Test
    fun `the approach says how far and which side`() {
        assertEquals(
            "Apollo Pharmacy is about 40 meters ahead, on your left.",
            GuidancePhraser.say(
                GuidanceEvent.ApproachingDestination(38.0, Side.LEFT),
                destinationName = "Apollo Pharmacy"
            )
        )
    }

    @Test
    fun `reassurance names the next turn`() {
        assertEquals(
            "On track. In 200 meters, turn left onto Tolstoy Marg.",
            GuidancePhraser.say(GuidanceEvent.OnTrack(tolstoy, 203.0, 400.0))
        )
        assertEquals(
            "On track. 300 meters to go.",
            GuidancePhraser.say(GuidanceEvent.OnTrack(null, null, 298.0))
        )
    }

    // ── Setting off ──

    @Test
    fun `setting off is described relative to where the walker faces`() {
        // Route heads east (90°); walker faces north (0°) → the route is to their right.
        val text = GuidancePhraser.departure(
            destinationName = "Apollo Pharmacy",
            totalM = 450.0, durationS = 330,
            routeBearingDeg = 90.0, facingDeg = 0.0,
            street = "Janpath", firstTurnM = 200.0
        )
        assertEquals(
            "Route to Apollo Pharmacy: 450 meters, about 6 minutes. " +
                "Turn to your right and walk along Janpath. First turn in 200 meters.",
            text
        )
    }

    @Test
    fun `setting off covers straight ahead, slight, and behind`() {
        fun start(route: Double, facing: Double) = GuidancePhraser.departure(
            "X", 100.0, 80, route, facing, street = null, firstTurnM = null
        )
        assertTrue(start(10.0, 0.0).contains("Walk straight ahead."))
        assertTrue(start(320.0, 0.0).contains("Bear slightly left and walk ahead."))
        assertTrue(start(180.0, 0.0).contains("Turn around and walk ahead."))
        assertTrue(start(10.0, 0.0).endsWith("Your destination is in 100 meters."))
    }

    @Test
    fun `without a heading the start says it will correct the walker`() {
        val text = GuidancePhraser.departure("X", 100.0, 80, 90.0, null, street = "Janpath", firstTurnM = null)
        assertTrue(text.contains("Start walking along Janpath. I'll tell you if it's the wrong way."))
    }

    @Test
    fun `nothing ever names a compass point`() {
        val samples = listOf(
            GuidancePhraser.departure("X", 450.0, 330, 90.0, 0.0, "Janpath", 200.0),
            GuidancePhraser.departure("X", 450.0, 330, 90.0, null, "Janpath", 200.0),
            GuidancePhraser.say(GuidanceEvent.Prepare(tolstoy, 33.0, right)),
            GuidancePhraser.say(GuidanceEvent.OnTrack(tolstoy, 203.0, 400.0)),
            GuidancePhraser.say(GuidanceEvent.WrongDirection),
            GuidancePhraser.say(GuidanceEvent.OffRoute(40.0)),
            GuidancePhraser.say(GuidanceEvent.GpsLost)
        )
        for (s in samples) assertFalse(s, compassWords.containsMatchIn(s))
    }

    @Test
    fun `a new route after leaving the old one skips the summary`() {
        val text = GuidancePhraser.departure(
            "Apollo Pharmacy", 450.0, 330, 90.0, 90.0,
            street = null, firstTurnM = 80.0, summary = false
        )
        assertEquals("New route. Walk straight ahead. First turn in 80 meters.", text)
    }

    @Test
    fun `without a route the destination is given as a distance and a side`() {
        assertEquals(
            "Apollo Pharmacy is 300 meters away, to your right.",
            GuidancePhraser.crowFlies("Apollo Pharmacy", 296.0, relativeDeg = 80.0)
        )
        assertEquals(
            "Apollo Pharmacy is 300 meters away, straight ahead.",
            GuidancePhraser.crowFlies("Apollo Pharmacy", 296.0, relativeDeg = -10.0)
        )
        assertEquals(
            "Apollo Pharmacy is 300 meters away, behind you.",
            GuidancePhraser.crowFlies("Apollo Pharmacy", 296.0, relativeDeg = 170.0)
        )
        assertEquals(
            "Apollo Pharmacy is 300 meters away in a straight line.",
            GuidancePhraser.crowFlies("Apollo Pharmacy", 296.0, relativeDeg = null)
        )
    }

    @Test
    fun `the next-turn summary is the turn and its street`() {
        assertEquals("turn left onto Tolstoy Marg", GuidancePhraser.maneuverPhrase(tolstoy))
        assertEquals("turn right", GuidancePhraser.maneuverPhrase(right))
    }

    @Test
    fun `how far gives distance, time and the next turn`() {
        assertEquals(
            "450 meters to apollo pharmacy, about 6 minutes. Next, in 200 meters, turn left onto Tolstoy Marg.",
            GuidancePhraser.progressReport("apollo pharmacy", 448.0, 330, "turn left onto Tolstoy Marg", 203.0)
        )
    }

    @Test
    fun `how far after the last turn says the destination is ahead`() {
        assertEquals(
            "40 meters to apollo pharmacy, under a minute. No more turns.",
            GuidancePhraser.progressReport("apollo pharmacy", 38.0, 30, null, null)
        )
    }
}
