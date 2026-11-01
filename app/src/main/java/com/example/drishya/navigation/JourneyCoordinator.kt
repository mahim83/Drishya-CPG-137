package com.example.drishya.navigation

/**
 * Joins the two halves of a journey so a user can ask for a street address from inside a
 * building and simply be walked there.
 *
 * Neither engine can do this alone. The indoor router knows corridors and doors but has no
 * idea where a pharmacy is; the outdoor router knows the pharmacy but cannot route someone
 * out of a building it has never seen inside. Asked for somewhere outdoors while indoors,
 * the honest plan is therefore two legs — **get to the exit, then walk the street** — and
 * the join between them has to happen by itself, because the moment it matters is the
 * moment the user is stepping through a door with a cane in one hand.
 *
 * The handoff is driven by [EnvironmentDetector], not by the indoor route "finishing":
 * arriving at a node called EXIT is a guess about the world, whereas the GPS settling to a
 * few metres is evidence of it. So the second leg starts when the user is genuinely
 * outside, whether they reached the exit the app planned or found their own way out.
 *
 * Pure Kotlin. It decides, it never acts — every outcome is an [Action] for the service to
 * perform — which keeps the whole state machine testable without a building or a sky.
 */
class JourneyCoordinator {

    data class Destination(val name: String, val lat: Double, val lng: Double)

    enum class Leg {
        /** Nothing planned. */
        NONE,

        /** A purely indoor goal: a room in the active map. */
        INDOOR_ONLY,

        /** Walking to the building exit, with an outdoor destination waiting. */
        INDOOR_TO_EXIT,

        /** Outside, walking the street route. */
        OUTDOOR
    }

    sealed class Action {
        /** Route indoors to [nodeToken] and say [say] first. */
        data class RouteIndoor(val nodeToken: String, val say: String) : Action()

        /** Begin street guidance to [destination], saying [say] first. */
        data class StartOutdoor(val destination: Destination, val say: String) : Action()

        /** Just speak — used when the situation changed but the plan did not. */
        data class Say(val text: String) : Action()

        object None : Action()
    }

    var leg: Leg = Leg.NONE
        private set

    /** The street destination waiting for the user to get outside, if any. */
    var pendingDestination: Destination? = null
        private set

    /**
     * The user asked for a real-world place.
     *
     * [exitToken] is the indoor node to head for, or null when no indoor map is loaded —
     * in which case there is nothing to route them to and the outdoor leg simply waits.
     */
    fun requestOutdoorDestination(
        destination: Destination,
        environment: EnvironmentDetector.Environment,
        exitToken: String?,
        hasUsableFix: Boolean = false
    ): Action {
        pendingDestination = destination

        if (environment == EnvironmentDetector.Environment.OUTDOOR) {
            leg = Leg.OUTDOOR
            return Action.StartOutdoor(destination, "Heading to ${destination.name}.")
        }

        // ── Not knowing where you are is not evidence that you are indoors ──
        //
        // This branch used to catch UNKNOWN as well as INDOOR, and it silently broke every
        // outdoor journey. The detector only commits to OUTDOOR after several fixes better
        // than its accuracy bar; a phone standing in a town among buildings sits above that
        // bar routinely. So the environment stayed UNKNOWN, this returned "I'll take you to
        // the exit first", and the street leg waited for a transition that never arrived.
        //
        // Observed on the field device: asked for a hostel 378 m away, it announced the
        // distance, routed to the demo map's LOBBY, said "step outside and I'll start
        // guiding you" — and then did nothing at all, forever.
        //
        // If a GPS fix exists at all, the phone can see satellites, which is far better
        // evidence of being outdoors than an undecided detector is of being indoors. Route
        // the street leg and let the detector correct us later if it turns out we are inside.
        if (environment == EnvironmentDetector.Environment.UNKNOWN && hasUsableFix) {
            leg = Leg.OUTDOOR
            return Action.StartOutdoor(destination, "Heading to ${destination.name}.")
        }

        // Genuinely indoors (or no fix at all): the user is not on a street, and starting
        // street guidance now would read them turns for a pavement they cannot reach.
        if (exitToken != null) {
            leg = Leg.INDOOR_TO_EXIT
            return Action.RouteIndoor(
                exitToken,
                "${destination.name} is outside. I'll take you to the exit first."
            )
        }

        leg = Leg.INDOOR_TO_EXIT
        return Action.Say(
            "${destination.name} is outside. Head out of the building and I'll guide you from there."
        )
    }

    /**
     * A last-resort start for a street leg that has been waiting too long.
     *
     * The handoff is meant to be driven by the environment detector, which is the right
     * design when it decides. When it does not — GPS hovering in the undecided band, which
     * is common in a built-up area — the user is left holding a destination the app
     * acknowledged and then never acted on. Silence is the worst possible answer for someone
     * who cannot look at the screen to see what went wrong.
     *
     * So: if a fix is available and the user has either moved a meaningful distance or waited
     * long enough, start guiding. Being wrong here costs a "you've gone indoors, guidance is
     * paused" a few seconds later. Being silent costs the whole journey.
     */
    fun considerStalledHandoff(hasUsableFix: Boolean, waitedMs: Long): Action {
        if (!isAwaitingOutdoorHandoff || !hasUsableFix) return Action.None
        if (waitedMs < STALLED_HANDOFF_MS) return Action.None
        val destination = pendingDestination ?: return Action.None

        leg = Leg.OUTDOOR
        return Action.StartOutdoor(destination, "Heading to ${destination.name}.")
    }

    /** The user asked for a room on the indoor map. Cancels any waiting street leg. */
    fun requestIndoorDestination(): Action {
        pendingDestination = null
        leg = Leg.INDOOR_ONLY
        return Action.None
    }

    /**
     * The environment changed. This is what actually performs the handoff.
     */
    fun onEnvironmentChanged(environment: EnvironmentDetector.Environment): Action {
        val destination = pendingDestination

        if (environment == EnvironmentDetector.Environment.OUTDOOR) {
            if (leg == Leg.INDOOR_TO_EXIT && destination != null) {
                leg = Leg.OUTDOOR
                return Action.StartOutdoor(
                    destination,
                    "You're outside. Now heading to ${destination.name}."
                )
            }
            return Action.None
        }

        if (environment == EnvironmentDetector.Environment.INDOOR && leg == Leg.OUTDOOR) {
            // Went back inside mid-route. The street route is kept — most of the time this
            // is a shop doorway or a covered walkway, and throwing the route away would
            // punish a thirty-second detour — but guidance is honest that it has paused.
            return Action.Say("You've gone indoors. Street guidance is paused.")
        }

        return Action.None
    }

    /**
     * The indoor leg reached its goal. Deliberately does NOT start the street leg: being
     * at a node labelled "exit" is not the same as being outside, and starting turn-by-turn
     * while still in a lobby would have the user turning into a wall. The environment
     * change is what starts it.
     */
    fun onIndoorArrival(): Action {
        val destination = pendingDestination ?: return Action.None
        if (leg != Leg.INDOOR_TO_EXIT) return Action.None
        return Action.Say(
            "You're at the exit. Step outside and I'll start guiding you to ${destination.name}."
        )
    }

    /** True while a street destination is waiting for the user to get outside. */
    val isAwaitingOutdoorHandoff: Boolean
        get() = leg == Leg.INDOOR_TO_EXIT && pendingDestination != null

    fun cancel() {
        leg = Leg.NONE
        pendingDestination = null
    }

    companion object {
        /**
         * Node names that mean "the way out", tried in order against the active map. A
         * recorded map's anchor is usually called Entrance — the same door, named from the
         * other direction.
         */
        val EXIT_TOKENS = listOf("EXIT", "ENTRANCE", "MAIN GATE", "GATE", "LOBBY", "DOOR")

        /**
         * How long a street leg may sit waiting for the environment to declare itself before
         * it starts anyway. Long enough to genuinely walk out of a building, short enough
         * that a user who was outdoors all along is not left standing there.
         */
        const val STALLED_HANDOFF_MS = 25_000L
    }
}
