package com.example.drishya.wakeword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The openWakeWord streaming pipeline, with the three neural networks replaced by fakes so
 * the buffering — the part that's easy to get subtly wrong — is pinned exactly:
 *
 *   80 ms of audio (1280 samples) + 480 samples of context → melspectrogram (×32 bins)
 *   → scaled /10 + 2 → last 76 frames → embedding (96) → last 16 embeddings → score.
 */
class WakeWordPipelineTest {

    private val melInputs = ArrayList<FloatArray>()
    private val embedInputs = ArrayList<Array<FloatArray>>()
    private val classifyInputs = ArrayList<Array<FloatArray>>()
    private var frameCounter = 0f
    private var scores = ArrayDeque<Float>()

    /** Fake melspectrogram: 8 frames per call, each frame filled with a running number. */
    private val mel: (FloatArray) -> Array<FloatArray> = { audio ->
        melInputs.add(audio.copyOf())
        Array(8) { FloatArray(32) { frameCounter }.also { frameCounter += 1f } }
    }

    /** Fake embedding: 96 values equal to the LAST mel frame's (scaled) value. */
    private val embed: (Array<FloatArray>) -> FloatArray = { window ->
        embedInputs.add(window.map { it.copyOf() }.toTypedArray())
        FloatArray(96) { window.last()[0] }
    }

    private val classify: (Array<FloatArray>) -> Float = { feats ->
        classifyInputs.add(feats.map { it.copyOf() }.toTypedArray())
        scores.removeFirstOrNull() ?: 0f
    }

    private fun pipeline(threshold: Float = 0.5f, cooldownMs: Long = 1500L) =
        WakeWordPipeline(mel, embed, classify, threshold, cooldownMs)

    private fun chunk(value: Short = 100) = ShortArray(1280) { value }

    @Test
    fun `each 80 ms step gives the melspectrogram 1280 new samples plus 480 of context`() {
        val p = pipeline()
        p.accept(chunk(1), nowMs = 0)
        p.accept(chunk(2), nowMs = 80)
        assertEquals(2, melInputs.size)
        assertTrue(melInputs.all { it.size == 1760 })
        // Second call: first 480 are the tail of chunk 1, last 1280 are chunk 2 — raw int16
        // scale, not normalised (that's what the model was trained on).
        assertEquals(1f, melInputs[1][0], 0f)
        assertEquals(1f, melInputs[1][479], 0f)
        assertEquals(2f, melInputs[1][480], 0f)
        assertEquals(2f, melInputs[1][1759], 0f)
    }

    @Test
    fun `audio in odd-sized pieces is stepped in 1280-sample chunks`() {
        val p = pipeline()
        p.accept(ShortArray(640), nowMs = 0)
        assertEquals(0, melInputs.size)
        p.accept(ShortArray(640), nowMs = 40)
        assertEquals(1, melInputs.size)
        p.accept(ShortArray(3000), nowMs = 80) // 2 more full steps, 440 left over
        assertEquals(3, melInputs.size)
    }

    @Test
    fun `melspectrogram output is scaled by divide-by-10 plus 2 before the embedding`() {
        val p = pipeline()
        p.accept(chunk(), nowMs = 0)
        // Fake frames 0..7 → scaled 2.0 … 2.7; the embedding's window ends with frame 7.
        assertEquals(2.7f, embedInputs[0].last()[0], 1e-5f)
    }

    @Test
    fun `the embedding sees exactly the latest 76 mel frames`() {
        val p = pipeline()
        repeat(12) { p.accept(chunk(), nowMs = it * 80L) } // 96 real frames produced
        val window = embedInputs.last()
        assertEquals(76, window.size)
        assertTrue(window.all { it.size == 32 })
        // Newest frame is #95 → 95/10 + 2; oldest of 76 is #20 → 20/10 + 2.
        assertEquals(11.5f, window.last()[0], 1e-4f)
        assertEquals(4.0f, window.first()[0], 1e-4f)
    }

    @Test
    fun `nothing is scored until 16 embeddings exist, then the latest 16 are used`() {
        val p = pipeline()
        repeat(15) { p.accept(chunk(), nowMs = it * 80L) }
        assertEquals(0, classifyInputs.size)
        p.accept(chunk(), nowMs = 15 * 80L)
        assertEquals(1, classifyInputs.size)
        val feats = classifyInputs[0]
        assertEquals(16, feats.size)
        assertTrue(feats.all { it.size == 96 })
        // Embeddings are in time order: each step's embedding equals its last frame.
        assertTrue(feats.first()[0] < feats.last()[0])
    }

    @Test
    fun `one utterance fires one detection`() {
        val p = pipeline()
        repeat(15) { p.accept(chunk(), nowMs = it * 80L) }
        scores.addAll(listOf(0.1f, 0.7f, 0.9f, 0.8f, 0.2f))
        val fired = (15 until 20).map { p.accept(chunk(), nowMs = it * 80L) }
        assertEquals(listOf(false, true, false, false, false), fired)
    }

    @Test
    fun `a second detection waits out the cooldown`() {
        val p = pipeline(cooldownMs = 1500L)
        repeat(15) { p.accept(chunk(), nowMs = it * 80L) }
        scores.addAll(listOf(0.9f, 0.1f, 0.9f))
        assertTrue(p.accept(chunk(), nowMs = 2_000))
        assertFalse(p.accept(chunk(), nowMs = 2_080))
        assertFalse("inside cooldown", p.accept(chunk(), nowMs = 2_500))
        scores.addAll(listOf(0.1f, 0.9f))
        assertFalse(p.accept(chunk(), nowMs = 3_600))
        assertTrue("after cooldown", p.accept(chunk(), nowMs = 3_680))
    }

    @Test
    fun `a score below the threshold never fires`() {
        val p = pipeline(threshold = 0.5f)
        repeat(15) { p.accept(chunk(), nowMs = it * 80L) }
        scores.addAll(List(20) { 0.49f })
        assertFalse((0 until 20).any { p.accept(chunk(), nowMs = 2_000L + it * 80L) })
    }

    @Test
    fun `reset forgets the audio, so stale speech can't trigger after the mic was handed over`() {
        val p = pipeline()
        repeat(20) { p.accept(chunk(), nowMs = it * 80L) }
        val before = classifyInputs.size
        p.reset()
        repeat(15) { p.accept(chunk(), nowMs = 5_000L + it * 80L) }
        assertEquals("must rebuild 16 fresh embeddings before scoring again", before, classifyInputs.size)
    }
}
