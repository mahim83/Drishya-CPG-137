package com.example.drishya.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ObjectInventoryTest {

    private fun seen(label: String, offset: Float = 0f, d: Float? = null) =
        SeenObject(label, 0.8f, offset, d)

    @Test
    fun `nothing seen says so and how to fix it`() {
        assertEquals(ObjectInventory.NOTHING_SEEN, ObjectInventory.describe(emptyList()))
    }

    @Test
    fun `one ranged object ahead`() {
        assertEquals(
            "I can see a chair ahead, about 2 meters away.",
            ObjectInventory.describe(listOf(seen("chair", 0f, 2.2f)))
        )
    }

    @Test
    fun `unranged objects get a side but no made-up distance`() {
        assertEquals("I can see a laptop on your left.", ObjectInventory.describe(listOf(seen("laptop", -0.6f))))
        assertEquals("I can see a phone on your right.", ObjectInventory.describe(listOf(seen("cell phone", 0.7f))))
    }

    @Test
    fun `several of a kind are counted, nearest first, three kinds at most`() {
        val spoken = ObjectInventory.describe(listOf(
            seen("person", 0.6f, 3.1f), seen("person", 0.5f, 4f),
            seen("chair", 0f, 1.1f),
            seen("laptop", -0.6f),
            seen("cup", 0.1f)
        ))
        // The cup (unranged, near centre) beats the laptop (unranged, off to the left):
        // among things without a distance, what is more directly in front comes first.
        assertEquals("I can see a chair ahead, about 1 meter away, 2 people on your right, about 3 meters away, and a cup ahead.", spoken)
    }

    @Test
    fun `two objects with a distance on the first keep the distance attached to it`() {
        // Field log: "a book ahead, very close and a phone on your right".
        assertEquals(
            "I can see a book ahead, very close, and a phone on your right.",
            ObjectInventory.describe(listOf(seen("book", 0f, 0.4f), seen("cell phone", 0.7f)))
        )
        assertEquals(
            "I can see a laptop ahead and a phone on your right.",
            ObjectInventory.describe(listOf(seen("laptop", 0f), seen("cell phone", 0.7f)))
        )
    }

    @Test
    fun `very close objects are said as very close, not zero meters`() {
        assertTrue(ObjectInventory.describe(listOf(seen("bottle", 0f, 0.4f))).contains("ahead, very close"))
    }

    @Test
    fun `names read naturally`() {
        assertEquals("TV", ObjectInventory.spokenName("tv"))
        assertEquals("table", ObjectInventory.spokenName("dining table"))
        assertEquals("I can see 2 mice ahead.", ObjectInventory.describe(listOf(seen("mouse"), seen("mouse", 0.1f))))
        assertEquals("I can see 2 benches ahead.", ObjectInventory.describe(listOf(seen("bench"), seen("bench", 0.1f))))
        assertEquals("I can see an umbrella ahead.", ObjectInventory.describe(listOf(seen("umbrella"))))
    }
}
