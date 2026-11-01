package com.example.drishya.navigation

import com.example.drishya.navigation.EnvironmentDetector.Environment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The join between the two engines is the part a user actually experiences as "it just
 * worked", and the part that strands them in a doorway when it doesn't. These pin the
 * whole handoff, including the cases where the user does something unplanned.
 */
class JourneyCoordinatorTest {

    private val journey = JourneyCoordinator()
    private val pharmacy = JourneyCoordinator.Destination("City Pharmacy", 28.61, 77.21)

    @Test
    fun `asking for a street address indoors routes to the exit first`() {
        val action = journey.requestOutdoorDestination(pharmacy, Environment.INDOOR, "EXIT")
        assertTrue(action is JourneyCoordinator.Action.RouteIndoor)
        assertEquals("EXIT", (action as JourneyCoordinator.Action.RouteIndoor).nodeToken)
        assertTrue(action.say.contains("exit"))
        assertEquals(JourneyCoordinator.Leg.INDOOR_TO_EXIT, journey.leg)
        assertTrue(journey.isAwaitingOutdoorHandoff)
    }

    @Test
    fun `stepping outside starts the street leg by itself`() {
        journey.requestOutdoorDestination(pharmacy, Environment.INDOOR, "EXIT")
        val action = journey.onEnvironmentChanged(Environment.OUTDOOR)

        assertTrue(action is JourneyCoordinator.Action.StartOutdoor)
        val start = action as JourneyCoordinator.Action.StartOutdoor
        assertEquals(pharmacy, start.destination)
        assertTrue(start.say.contains("City Pharmacy"))
        assertEquals(JourneyCoordinator.Leg.OUTDOOR, journey.leg)
    }

    @Test
    fun `asking for a street address while already outside skips the indoor leg`() {
        val action = journey.requestOutdoorDestination(pharmacy, Environment.OUTDOOR, "EXIT")
        assertTrue(action is JourneyCoordinator.Action.StartOutdoor)
        assertEquals(JourneyCoordinator.Leg.OUTDOOR, journey.leg)
        assertFalse(journey.isAwaitingOutdoorHandoff)
    }

    @Test
    fun `reaching the exit does not start street guidance on its own`() {
        journey.requestOutdoorDestination(pharmacy, Environment.INDOOR, "EXIT")
        val action = journey.onIndoorArrival()

        // Standing at a node called EXIT is a claim about the map, not evidence of being
        // outside — turn-by-turn started here would be read out inside a lobby.
        assertTrue(action is JourneyCoordinator.Action.Say)
        assertEquals(JourneyCoordinator.Leg.INDOOR_TO_EXIT, journey.leg)
        assertTrue(journey.isAwaitingOutdoorHandoff)
    }

    @Test
    fun `finding their own way out still hands off`() {
        journey.requestOutdoorDestination(pharmacy, Environment.INDOOR, "EXIT")
        // No indoor arrival at all — they used a different door. The environment is what
        // matters, so guidance still starts.
        val action = journey.onEnvironmentChanged(Environment.OUTDOOR)
        assertTrue(action is JourneyCoordinator.Action.StartOutdoor)
    }

    @Test
    fun `with no indoor map it still accepts the destination and waits`() {
        val action = journey.requestOutdoorDestination(pharmacy, Environment.INDOOR, exitToken = null)
        assertTrue(action is JourneyCoordinator.Action.Say)
        assertTrue(journey.isAwaitingOutdoorHandoff)
        // And the handoff still works once they get out.
        assertTrue(
            journey.onEnvironmentChanged(Environment.OUTDOOR)
                is JourneyCoordinator.Action.StartOutdoor
        )
    }

    @Test
    fun `an unknown environment is treated as not-yet-outside`() {
        val action = journey.requestOutdoorDestination(pharmacy, Environment.UNKNOWN, "EXIT")
        assertTrue(action is JourneyCoordinator.Action.RouteIndoor)
    }

    @Test
    fun `going back indoors pauses rather than discarding the route`() {
        journey.requestOutdoorDestination(pharmacy, Environment.OUTDOOR, "EXIT")
        val action = journey.onEnvironmentChanged(Environment.INDOOR)
        assertTrue(action is JourneyCoordinator.Action.Say)
        assertTrue((action as JourneyCoordinator.Action.Say).text.contains("paused"))
        // A shop doorway must not cost the user their route.
        assertEquals(pharmacy, journey.pendingDestination)
    }

    @Test
    fun `asking for a room cancels a waiting street destination`() {
        journey.requestOutdoorDestination(pharmacy, Environment.INDOOR, "EXIT")
        journey.requestIndoorDestination()

        assertEquals(JourneyCoordinator.Leg.INDOOR_ONLY, journey.leg)
        assertNull(journey.pendingDestination)
        // Going outside now must NOT resurrect the abandoned street route.
        assertTrue(journey.onEnvironmentChanged(Environment.OUTDOOR) is JourneyCoordinator.Action.None)
    }

    @Test
    fun `stepping outside with nothing planned does nothing`() {
        assertTrue(journey.onEnvironmentChanged(Environment.OUTDOOR) is JourneyCoordinator.Action.None)
    }

    @Test
    fun `the handoff fires once, not on every later fix`() {
        journey.requestOutdoorDestination(pharmacy, Environment.INDOOR, "EXIT")
        assertTrue(journey.onEnvironmentChanged(Environment.OUTDOOR) is JourneyCoordinator.Action.StartOutdoor)
        // Already on the street leg: further outdoor confirmations must not re-announce
        // or re-plan the route the user is already following.
        assertTrue(journey.onEnvironmentChanged(Environment.OUTDOOR) is JourneyCoordinator.Action.None)
    }

    @Test
    fun `cancelling clears everything`() {
        journey.requestOutdoorDestination(pharmacy, Environment.INDOOR, "EXIT")
        journey.cancel()
        assertEquals(JourneyCoordinator.Leg.NONE, journey.leg)
        assertNull(journey.pendingDestination)
        assertFalse(journey.isAwaitingOutdoorHandoff)
    }

    // ── The bug that silently killed every street journey ──

    @Test
    fun `an undecided environment does not block the street leg when a fix exists`() {
        // Asked for a hostel 378 m away, the field device announced the distance, routed to
        // the demo map's LOBBY, said "step outside and I'll start guiding you" — and then
        // never did anything at all. The detector had not committed to OUTDOOR (GPS was
        // reporting 20 m, inside its undecided band), and UNKNOWN was being treated as
        // "indoors" — so the handoff waited on a transition that never arrived.
        val action = journey.requestOutdoorDestination(
            JourneyCoordinator.Destination("Hostel N", 30.36, 76.37),
            Environment.UNKNOWN,
            exitToken = "LOBBY",
            hasUsableFix = true
        )
        assertTrue(
            "not knowing where you are is not evidence of being indoors",
            action is JourneyCoordinator.Action.StartOutdoor
        )
        assertEquals(JourneyCoordinator.Leg.OUTDOOR, journey.leg)
    }

    @Test
    fun `with no fix at all the exit leg is still the honest plan`() {
        val action = journey.requestOutdoorDestination(
            JourneyCoordinator.Destination("Hostel N", 30.36, 76.37),
            Environment.UNKNOWN,
            exitToken = "LOBBY",
            hasUsableFix = false
        )
        assertTrue(action is JourneyCoordinator.Action.RouteIndoor)
    }

    @Test
    fun `being genuinely indoors still routes to the exit first`() {
        val action = journey.requestOutdoorDestination(
            JourneyCoordinator.Destination("Hostel N", 30.36, 76.37),
            Environment.INDOOR,
            exitToken = "LOBBY",
            hasUsableFix = true
        )
        assertTrue(action is JourneyCoordinator.Action.RouteIndoor)
    }

    @Test
    fun `a stalled handoff eventually starts guiding rather than staying silent`() {
        journey.requestOutdoorDestination(
            JourneyCoordinator.Destination("Hostel N", 30.36, 76.37),
            Environment.INDOOR,
            exitToken = "LOBBY",
            hasUsableFix = true
        )
        assertTrue(journey.isAwaitingOutdoorHandoff)

        assertTrue(
            "not yet — the user may genuinely still be walking out",
            journey.considerStalledHandoff(hasUsableFix = true, waitedMs = 5_000L)
                is JourneyCoordinator.Action.None
        )

        val rescue = journey.considerStalledHandoff(
            hasUsableFix = true,
            waitedMs = JourneyCoordinator.STALLED_HANDOFF_MS + 1
        )
        assertTrue(
            "silence is the worst answer for someone who cannot see the screen",
            rescue is JourneyCoordinator.Action.StartOutdoor
        )
    }

    @Test
    fun `a stalled handoff without a fix keeps waiting rather than guessing`() {
        journey.requestOutdoorDestination(
            JourneyCoordinator.Destination("Hostel N", 30.36, 76.37),
            Environment.INDOOR,
            exitToken = "LOBBY",
            hasUsableFix = true
        )
        assertTrue(
            journey.considerStalledHandoff(hasUsableFix = false, waitedMs = 60_000L)
                is JourneyCoordinator.Action.None
        )
    }
}
