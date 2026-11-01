package com.example.drishya.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Where am I" is the question a lost person asks, so the answer has to be sayable.
 *
 * The raw Geocoding response is not. These are real strings the API returned for the field
 * device's own position in Patiala.
 */
class SpokenAddressTest {

    @Test
    fun `a real Patiala address is shortened to the part worth hearing`() {
        val raw = "9937+2XP Hostel H, Adarsh Nagar, MaharajaYadvindra Enclave, " +
            "Prem Nagar, Patiala, Punjab 147004, India"
        // The plus code, the postcode, the country and the enclave sprawl all go; what is
        // left is where you are and what town you are in.
        assertEquals("Hostel H, Adarsh Nagar, Patiala", SpokenAddress.forSpeech(raw))
    }

    @Test
    fun `a plus code prefix is never spoken`() {
        val out = SpokenAddress.forSpeech("9937+2XP Hostel H, Adarsh Nagar, Patiala, Punjab 147004, India")
        assertTrue("a grid reference read aloud is noise", out!!.startsWith("Hostel H"))
    }

    @Test
    fun `an address that is only a plus code is refused rather than read out`() {
        assertNull(SpokenAddress.forSpeech("9928+P4 Patiala, Punjab, India")?.takeIf {
            it.contains("+")
        })
        assertNull(SpokenAddress.forSpeech("9928+P4"))
    }

    @Test
    fun `the country and postcode are dropped`() {
        val out = SpokenAddress.forSpeech(
            "147, Nabha Rd, Adarsh Nagar, Century Enclave, Patiala, Punjab 147004, India"
        )!!
        assertTrue("country adds nothing", !out.contains("India"))
        assertTrue("postcode is unspeakable", !out.contains("147004"))
        assertEquals("147, Nabha Rd, Patiala", out)
    }

    @Test
    fun `a short address is left alone`() {
        assertEquals("12 Mall Road, Shimla", SpokenAddress.forSpeech("12 Mall Road, Shimla"))
    }

    @Test
    fun `a single component survives`() {
        assertEquals("Patiala", SpokenAddress.forSpeech("Patiala"))
    }

    @Test
    fun `nothing usable yields nothing, so the caller can say so`() {
        assertNull(SpokenAddress.forSpeech(null))
        assertNull(SpokenAddress.forSpeech(""))
        assertNull(SpokenAddress.forSpeech("   "))
    }

    @Test
    fun `plus codes are recognised on their own`() {
        assertTrue(SpokenAddress.looksLikePlusCode("9937+2XP"))
        assertTrue(SpokenAddress.looksLikePlusCode("9928+P4"))
        assertTrue(!SpokenAddress.looksLikePlusCode("Nabha Rd"))
    }
}
