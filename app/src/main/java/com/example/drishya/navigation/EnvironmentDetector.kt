package com.example.drishya.navigation

/**
 * Decides whether the user is INDOORS or OUTDOORS, so the right navigation engine drives.
 *
 * The signal is GPS accuracy. Under open sky a phone settles to a handful of metres; inside
 * a building the fix degrades to tens of metres or stops arriving at all. That is a blunt
 * instrument, but it is the only one this hardware offers — the device has no barometer and
 * no WiFi RTT, both of which were checked and ruled out.
 *
 * Two rules matter more than the thresholds:
 *
 *  1. HYSTERESIS. Entering and leaving use different bars, and each needs several
 *     consecutive fixes. A doorway sits exactly on the boundary, and a mode that flips
 *     back and forth there would re-announce, re-route and contradict itself at the one
 *     moment the user most needs a straight answer.
 *
 *  2. THE USER OVERRIDES. Once someone says which mode they want, automatic switching
 *     stands down until they release it. An auto-switch that is wrong is worse than no
 *     auto-switch at all, because it takes control away precisely when the app has
 *     misread the situation.
 *
 * Pure Kotlin so the whole state machine is testable without a phone or a sky.
 */
class EnvironmentDetector {

    enum class Environment { UNKNOWN, INDOOR, OUTDOOR }

    /** Current belief, including a manual override if one is in force. */
    var environment: Environment = Environment.UNKNOWN
        private set

    /** True while the user has pinned the mode by voice. */
    var isManuallyOverridden: Boolean = false
        private set

    private var outdoorVotes = 0
    private var indoorVotes = 0

    /**
     * Feeds one GPS fix. [accuracyM] is the reported horizontal accuracy; pass
     * [NO_FIX_ACCURACY_M] (or anything large) when no fix arrived at all.
     *
     * Returns the new environment when it CHANGED this call, else null — so callers can
     * announce transitions without tracking previous state themselves.
     */
    fun noteFix(accuracyM: Float): Environment? {
        if (isManuallyOverridden) return null

        when {
            accuracyM in 0f..OUTDOOR_ACCURACY_M -> {
                outdoorVotes++
                indoorVotes = 0
            }
            accuracyM >= INDOOR_ACCURACY_M -> {
                indoorVotes++
                outdoorVotes = 0
            }
            else -> {
                // Between the bars: the doorway band. Deliberately changes nothing, which
                // is what stops the mode oscillating while someone stands in an entrance.
                return null
            }
        }

        val decided = when {
            outdoorVotes >= REQUIRED_VOTES -> Environment.OUTDOOR
            indoorVotes >= REQUIRED_VOTES -> Environment.INDOOR
            else -> return null
        }

        if (decided == environment) return null
        environment = decided
        return decided
    }

    /** Pins the mode until [clearOverride]. */
    fun override(target: Environment) {
        isManuallyOverridden = true
        environment = target
        outdoorVotes = 0
        indoorVotes = 0
    }

    /** Hands control back to automatic detection, starting from a clean slate. */
    fun clearOverride() {
        isManuallyOverridden = false
        outdoorVotes = 0
        indoorVotes = 0
    }

    fun reset() {
        environment = Environment.UNKNOWN
        isManuallyOverridden = false
        outdoorVotes = 0
        indoorVotes = 0
    }

    companion object {
        /** At least this good ⇒ counts as a vote for open sky. */
        const val OUTDOOR_ACCURACY_M = 15f

        /**
         * This bad (or no fix) ⇒ counts as a vote for indoors.
         *
         * The gap between the two bars IS the hysteresis, and it was widened after the
         * field reported the mode flipping repeatedly: sitting near a window, accuracy
         * wanders across a narrow band all day, and every crossing was a state change.
         * Readings between 15 m and 45 m now decide nothing at all.
         */
        const val INDOOR_ACCURACY_M = 45f

        /** Consecutive agreeing fixes needed to switch. At a 5 s location cadence this is
         * roughly twenty seconds of consistent evidence before the mode moves. */
        const val REQUIRED_VOTES = 4

        /** Stand-in accuracy for "no fix at all". */
        const val NO_FIX_ACCURACY_M = 9999f
    }
}
