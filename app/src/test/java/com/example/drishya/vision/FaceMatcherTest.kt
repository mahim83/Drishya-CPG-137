package com.example.drishya.vision

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the face-matching math and the enrolled-people store — the pure logic
 * underneath face recognition, testable without a camera or TFLite.
 */
class FaceMatcherTest {

    private fun vec(vararg v: Float) = v

    // ── Cosine similarity ──

    @Test
    fun `identical vectors score 1`() {
        val a = floatArrayOf(0.5f, -1.2f, 3.3f, 0.01f)
        assertEquals(1f, FaceMatcher.cosineSimilarity(a, a), 1e-5f)
    }

    @Test
    fun `orthogonal vectors score 0`() {
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(0f, 1f)
        assertEquals(0f, FaceMatcher.cosineSimilarity(a, b), 1e-6f)
    }

    @Test
    fun `opposite vectors score -1`() {
        val a = floatArrayOf(2f, -3f)
        val b = floatArrayOf(-2f, 3f)
        assertEquals(-1f, FaceMatcher.cosineSimilarity(a, b), 1e-5f)
    }

    @Test
    fun `zero vector scores 0 instead of dividing by zero`() {
        val a = floatArrayOf(0f, 0f, 0f)
        val b = floatArrayOf(1f, 2f, 3f)
        assertEquals(0f, FaceMatcher.cosineSimilarity(a, b), 0f)
    }

    // ── Gallery matching ──

    private val rahulShot = floatArrayOf(1f, 0.9f, 0.1f, 0f)
    private val simaShot = floatArrayOf(-0.8f, 0.1f, 1f, 0.4f)
    private val gallery = listOf(
        EnrolledPerson("Rahul", listOf(rahulShot)),
        EnrolledPerson("Sima", listOf(simaShot))
    )

    @Test
    fun `live embedding close to an enrolled shot matches that person`() {
        // Rahul's shot with small noise — same face, slightly different angle/light.
        val live = floatArrayOf(0.95f, 0.92f, 0.12f, 0.02f)
        val match = FaceMatcher.bestMatch(live, gallery)
        assertNotNull(match)
        assertEquals("Rahul", match!!.name)
        assertTrue("similarity should be high, was ${match.similarity}", match.similarity > 0.9f)
    }

    @Test
    fun `unrelated embedding matches nobody`() {
        val stranger = floatArrayOf(0.1f, -1f, -0.9f, 0.8f)
        assertNull(FaceMatcher.bestMatch(stranger, gallery))
    }

    @Test
    fun `person is matched by their BEST shot not their average`() {
        // One stale shot points away; the fresh second shot matches the live face.
        val fresh = floatArrayOf(0f, 1f, 1f, 0f)
        val stale = floatArrayOf(-1f, 0f, 0f, -1f)
        val person = EnrolledPerson("Amit", listOf(stale, fresh))
        val live = floatArrayOf(0.05f, 0.98f, 1.02f, 0.01f)
        val match = FaceMatcher.bestMatch(live, listOf(person))
        assertNotNull(match)
        assertEquals("Amit", match!!.name)
    }

    @Test
    fun `mismatched embedding sizes are skipped not crashed`() {
        val tiny = EnrolledPerson("Broken", listOf(floatArrayOf(1f, 1f)))
        val live = floatArrayOf(1f, 1f, 1f, 1f)
        assertNull(FaceMatcher.bestMatch(live, listOf(tiny)))
    }

    @Test
    fun `two near-identical enrolled people are refused rather than guessed`() {
        // Field failure: lookalikes (or two mediocre enrollments) both cleared the
        // threshold and the app confidently announced whichever won by a hair. Saying
        // the wrong name is worse for a blind user than saying nothing.
        val twinA = EnrolledPerson("Anil", listOf(floatArrayOf(1f, 1f, 0f, 0f)))
        val twinB = EnrolledPerson("Sunil", listOf(floatArrayOf(1f, 0.99f, 0.01f, 0f)))
        val live = floatArrayOf(1f, 0.995f, 0.005f, 0f)
        assertNull(FaceMatcher.bestMatch(live, listOf(twinA, twinB)))
    }

    @Test
    fun `a clear winner is still matched when others are enrolled`() {
        val live = floatArrayOf(0.95f, 0.92f, 0.12f, 0.02f) // Rahul-ish
        val match = FaceMatcher.bestMatch(live, gallery)
        assertNotNull(match)
        assertEquals("Rahul", match!!.name)
    }

    // ── FaceStore persistence ──

    private fun tempStore(): Pair<FaceStore, File> {
        val file = File.createTempFile("faces", ".json").apply { delete() }
        return FaceStore(file) to file
    }

    @Test
    fun `enrolled people survive a reload round trip`() {
        val (store, file) = tempStore()
        store.addPerson("Rahul", listOf(rahulShot, floatArrayOf(0.9f, 1f, 0f, 0.1f)))
        store.addPerson("Sima", listOf(simaShot))

        val reloaded = FaceStore(file).loadIfChanged()
        assertEquals(listOf("Rahul", "Sima"), reloaded.map { it.name })
        assertEquals(2, reloaded[0].embeddings.size)
        assertEquals(rahulShot.toList(), reloaded[0].embeddings[0].toList())
        file.delete()
    }

    @Test
    fun `re-enrolling a name replaces the old shots`() {
        val (store, file) = tempStore()
        store.addPerson("Rahul", listOf(rahulShot))
        val newShot = floatArrayOf(0f, 0f, 1f, 1f)
        store.addPerson("rahul", listOf(newShot)) // case-insensitive replace

        val people = FaceStore(file).loadIfChanged()
        assertEquals(1, people.size)
        assertEquals(1, people[0].embeddings.size)
        assertEquals(newShot.toList(), people[0].embeddings[0].toList())
        file.delete()
    }

    @Test
    fun `removePerson deletes and reports honestly`() {
        val (store, file) = tempStore()
        store.addPerson("Rahul", listOf(rahulShot))
        assertTrue(store.removePerson("Rahul"))
        assertFalse(store.removePerson("Rahul")) // already gone
        assertTrue(FaceStore(file).loadIfChanged().isEmpty())
        file.delete()
    }

    @Test
    fun `corrupt gallery file yields empty list not a crash`() {
        val file = File.createTempFile("faces", ".json")
        file.writeText("{not valid json]]]")
        assertTrue(FaceStore(file).loadIfChanged().isEmpty())
        file.delete()
    }
}
