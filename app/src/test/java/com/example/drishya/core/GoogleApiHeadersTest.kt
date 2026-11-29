package com.example.drishya.core

import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GoogleApiHeadersTest {

    @Test
    fun `sha1 is uppercase hex with no separators, as Google expects`() {
        // SHA-1("abc") is a published test vector.
        assertEquals(
            "A9993E364706816ABA3E25717850C26C9CD0D89D",
            GoogleApiHeaders.sha1Hex("abc".toByteArray())
        )
    }

    @Test
    fun `adds nothing before init, so JVM callers and early requests are unaffected`() {
        val connection = URL("https://example.com").openConnection() as HttpURLConnection
        GoogleApiHeaders.apply(connection)
        assertNull(connection.getRequestProperty("X-Android-Package"))
        assertNull(connection.getRequestProperty("X-Android-Cert"))
    }
}
