package com.example.drishya.navigation

/**
 * Turns a Geocoding API address into something worth saying out loud.
 *
 * "Where am I" is one of the most valuable questions this app can answer, and the raw
 * answer is unusable. Google returns things like:
 *
 *     9937+2XP Hostel H, Adarsh Nagar, MaharajaYadvindra Enclave, Prem Nagar,
 *     Patiala, Punjab 147004, India
 *
 * Read aloud that is fourteen seconds of mostly postcode, opening with a plus code — a
 * machine-readable grid reference that a listener has no use for and cannot act on. The
 * useful part is the first line or two and the town.
 *
 * Pure Kotlin so the shaping is testable without a network or a fix.
 */
object SpokenAddress {

    /**
     * Shortens [formattedAddress] for speech: the specific part, then the town.
     * Returns null when nothing usable survives.
     */
    fun forSpeech(formattedAddress: String?): String? {
        if (formattedAddress.isNullOrBlank()) return null

        var parts = formattedAddress.split(",").map { it.trim() }.filter { it.isNotBlank() }
        if (parts.isEmpty()) return null

        // The country is never news to someone asking where they are — but only a full
        // address has one. On a two-part address the last component IS the town, and
        // dropping it turned "12 Mall Road, Shimla" into "12 Mall Road", which answers
        // where on a street you are without saying which town it is in.
        if (parts.size >= MIN_PARTS_WITH_COUNTRY &&
            parts.last().length > 2 &&
            !hasDigits(parts.last())
        ) {
            parts = parts.dropLast(1)
        }
        // "Punjab 147004" — a state plus a postcode, neither of which helps you walk.
        parts = parts.filterNot { isStateWithPostcode(it) }
        if (parts.isEmpty()) return null

        // A leading plus code ("9937+2XP Hostel H") is a grid reference, not a place name.
        parts = parts.mapIndexed { index, part ->
            if (index == 0) stripPlusCode(part) else part
        }.filter { it.isNotBlank() }
        if (parts.isEmpty()) return null

        // A bare plus code with nothing else is not an answer worth speaking.
        if (parts.size == 1 && looksLikePlusCode(parts.first())) return null

        // The specific bit, then the town — skipping the sprawl of enclave names between.
        val head = parts.take(SPECIFIC_PARTS)
        val town = parts.lastOrNull()?.takeIf { it !in head }
        return (head + listOfNotNull(town)).joinToString(", ")
    }

    /** True when the whole component is just a plus code, e.g. "9928+P4". */
    fun looksLikePlusCode(text: String): Boolean = PLUS_CODE.matches(text.trim())

    private fun stripPlusCode(part: String): String =
        part.replace(PLUS_CODE_PREFIX, "").trim()

    private fun isStateWithPostcode(part: String): Boolean = STATE_POSTCODE.matches(part.trim())

    private fun hasDigits(text: String): Boolean = text.any { it.isDigit() }

    /** Below this many components, the last one is the town, not a country. */
    private const val MIN_PARTS_WITH_COUNTRY = 3

    /** How much of the specific address to keep before jumping to the town. */
    private const val SPECIFIC_PARTS = 2

    // Open Location Code: 4+ chars, a '+', then 2 or more. "9937+2XP".
    private val PLUS_CODE = Regex("^[23456789CFGHJMPQRVWX]{4,8}\\+[23456789CFGHJMPQRVWX]{2,3}$")
    private val PLUS_CODE_PREFIX =
        Regex("^[23456789CFGHJMPQRVWX]{4,8}\\+[23456789CFGHJMPQRVWX]{2,3}\\s*")

    // "Punjab 147004", "Haryana 122001" — a region name followed by a postal code.
    private val STATE_POSTCODE = Regex("^[A-Za-z .]+\\s+\\d{4,6}$")
}
