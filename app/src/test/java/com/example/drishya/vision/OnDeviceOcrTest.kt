package com.example.drishya.vision

import com.example.drishya.vision.OnDeviceOcr.Result
import com.example.drishya.vision.OnDeviceOcr.Script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class OnDeviceOcrTest {

    private fun result(script: Script, vararg lines: String) =
        Result(lines.toList(), confidence = 0.9f, wordCount = lines.size, script = script)

    @Test
    fun `mean confidence averages reported values`() {
        assertEquals(0.7f, OnDeviceOcr.meanConfidence(listOf(0.6f, 0.8f))!!, 1e-6f)
    }

    @Test
    fun `zero means not reported and is left out of the mean`() {
        assertEquals(0.9f, OnDeviceOcr.meanConfidence(listOf(0f, 0.9f, 0f))!!, 1e-6f)
    }

    @Test
    fun `no reported confidence is unknown, not low`() {
        assertNull(OnDeviceOcr.meanConfidence(listOf(0f, 0f)))
        assertNull(OnDeviceOcr.meanConfidence(emptyList()))
    }

    @Test
    fun `a Hindi sign is read by the Devanagari model`() {
        val latin = result(Script.LATIN)
        val dev = result(Script.DEVANAGARI, "निकास", "EXIT")
        assertSame(dev, OnDeviceOcr.choose(latin, dev))
    }

    @Test
    fun `English-only text keeps the Latin model's reading`() {
        val latin = result(Script.LATIN, "Room 201 Accounts")
        val dev = result(Script.DEVANAGARI, "Roorn 2O1 Accounts")
        assertSame(latin, OnDeviceOcr.choose(latin, dev))
    }

    @Test
    fun `one model failing still gives the other's reading`() {
        val latin = result(Script.LATIN, "EXIT")
        val dev = result(Script.DEVANAGARI, "निकास")
        assertSame(latin, OnDeviceOcr.choose(latin, null))
        assertSame(dev, OnDeviceOcr.choose(null, dev))
        assertNull(OnDeviceOcr.choose(null, null))
    }

    @Test
    fun `Latin finding nothing falls back to the Devanagari model's reading`() {
        val latin = result(Script.LATIN)
        val dev = result(Script.DEVANAGARI, "EXIT")
        assertSame(dev, OnDeviceOcr.choose(latin, dev))
    }
}
