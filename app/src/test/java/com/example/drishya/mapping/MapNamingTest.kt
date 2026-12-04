package com.example.drishya.mapping

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapNamingTest {

    private val dec4 = Calendar.getInstance(TimeZone.getDefault()).apply { set(2026, Calendar.DECEMBER, 4, 12, 0) }.timeInMillis

    @Test
    fun `the AI's name wins`() {
        assertEquals("College Block C", MapNaming.choose("College Block C", "IMG_2031.jpg", dec4))
    }

    @Test
    fun `a title printed in capitals is spoken in title case`() {
        assertEquals("City Hospital Opd Wing", MapNaming.clean("CITY HOSPITAL OPD WING"))
        assertEquals("Flat 3B", MapNaming.clean("Flat 3B"))
    }

    @Test
    fun `quotes, stray punctuation and extra spaces are tidied`() {
        assertEquals("Two-bedroom home", MapNaming.clean("  \"Two-bedroom   home.\" "))
    }

    @Test
    fun `an over-long name is cut at a word boundary`() {
        val name = MapNaming.clean("Government Senior Secondary School Main Building Ground Floor East Wing")!!
        assertEquals(true, name.length <= MapNaming.MAX_LENGTH)
        assertEquals(false, name.endsWith(" "))
        assertEquals("Government Senior Secondary School Main", name)
    }

    @Test
    fun `a blank AI name falls back to the file name`() {
        assertEquals("Sample Map 3 College", MapNaming.choose("  ", "sample_map_3_college.png", dec4))
        assertEquals("Hostel Ground Floor", MapNaming.choose(null, "hostel-ground-floor.jpeg", dec4))
    }

    @Test
    fun `camera serials and number-only file names are not names`() {
        for (f in listOf("IMG_20261204_011500.jpg", "PXL_20261204.jpg", "Screenshot_2026-12-04-01-15.png",
                         "WhatsApp Image 2026-06-28 at 02.44.10.jpeg", "1733275200.jpg", "image.png")) {
            assertNull(f, MapNaming.fromFileName(f))
        }
    }

    @Test
    fun `with nothing to go on, the date names it`() {
        assertEquals("Floor plan, Dec 4", MapNaming.choose(null, "IMG_2031.jpg", dec4))
        assertEquals("Floor plan, Dec 4", MapNaming.choose(null, null, dec4))
    }
}
