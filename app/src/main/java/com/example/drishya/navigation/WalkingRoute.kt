package com.example.drishya.navigation

/** Which side of the walker something is on. */
enum class Side { LEFT, RIGHT }

/**
 * The kinds of turn a pedestrian actually makes. Routing services have more (ramps, merges,
 * ferries); those collapse into the nearest thing a walker does.
 */
enum class ManeuverType {
    DEPART,
    STRAIGHT,
    SLIGHT_LEFT, LEFT, SHARP_LEFT,
    SLIGHT_RIGHT, RIGHT, SHARP_RIGHT,
    KEEP_LEFT, KEEP_RIGHT,
    UTURN,
    ROUNDABOUT,
    ARRIVE,
    OTHER;

    /** Whether the walker has to do anything here. Straight-on and renamed streets don't. */
    val needsAction: Boolean
        get() = this != STRAIGHT && this != DEPART && this != OTHER && this != ARRIVE

    companion object {
        /** Google Routes v2 `navigationInstruction.maneuver`. */
        fun fromGoogle(name: String): ManeuverType = when (name) {
            "DEPART" -> DEPART
            "STRAIGHT", "NAME_CHANGE" -> STRAIGHT
            "TURN_SLIGHT_LEFT" -> SLIGHT_LEFT
            "TURN_LEFT" -> LEFT
            "TURN_SHARP_LEFT" -> SHARP_LEFT
            "TURN_SLIGHT_RIGHT" -> SLIGHT_RIGHT
            "TURN_RIGHT" -> RIGHT
            "TURN_SHARP_RIGHT" -> SHARP_RIGHT
            "FORK_LEFT", "RAMP_LEFT" -> KEEP_LEFT
            "FORK_RIGHT", "RAMP_RIGHT", "MERGE" -> KEEP_RIGHT
            "UTURN_LEFT", "UTURN_RIGHT" -> UTURN
            "ROUNDABOUT_LEFT", "ROUNDABOUT_RIGHT", "ROUNDABOUT_CLOCKWISE",
            "ROUNDABOUT_COUNTERCLOCKWISE" -> ROUNDABOUT
            else -> OTHER
        }

        /** OSRM `maneuver.type` + `maneuver.modifier`. */
        fun fromOsrm(type: String, modifier: String): ManeuverType = when (type) {
            "depart" -> DEPART
            "arrive" -> ARRIVE
            "roundabout", "rotary", "roundabout turn", "exit roundabout", "exit rotary" -> ROUNDABOUT
            "fork", "merge", "on ramp", "off ramp" ->
                if (modifier.contains("left")) KEEP_LEFT else KEEP_RIGHT
            else -> when (modifier) {
                "sharp left" -> SHARP_LEFT
                "left" -> LEFT
                "slight left" -> SLIGHT_LEFT
                "sharp right" -> SHARP_RIGHT
                "right" -> RIGHT
                "slight right" -> SLIGHT_RIGHT
                "uturn" -> UTURN
                "straight" -> STRAIGHT
                else -> if (type == "continue" || type == "new name") STRAIGHT else OTHER
            }
        }
    }
}

/**
 * One point on a route where something happens, stripped of sighted-only phrasing.
 * [at] is where the maneuver happens (the start of the routing service's step).
 */
data class Maneuver(
    val type: ManeuverType,
    val at: Geo.LatLng,
    /** The street the walker is on after this maneuver, if known. */
    val street: String? = null,
    /** Something the route passes on this stretch ("State Bank of India"), if known. */
    val landmark: String? = null,
    val landmarkSide: Side? = null
)

/** A walking route as the guidance engine consumes it. Provider-neutral. */
data class WalkingRoute(
    val path: List<Geo.LatLng>,
    val maneuvers: List<Maneuver>,
    val totalDistanceM: Double,
    val durationSeconds: Int,
    val destination: Geo.LatLng,
    /** Side of the street the destination is on, when the routing service says. */
    val destinationSide: Side? = null
)
