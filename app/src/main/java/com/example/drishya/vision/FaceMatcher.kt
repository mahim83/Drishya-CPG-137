package com.example.drishya.vision

import kotlin.math.sqrt

/**
 * Pure face-matching math: cosine similarity between embeddings and gallery search.
 * No Android dependencies — fully covered by JVM unit tests.
 *
 * Embeddings come from MobileFaceNet (192 floats). Two shots of the SAME person score
 * roughly 0.7–0.95 cosine similarity; different people land well below 0.5. The match
 * threshold sits between those bands with margin on both sides.
 */
object FaceMatcher {

    /**
     * Minimum cosine similarity to accept "this is the same person". Kept moderate rather
     * than severe because two independent guards already stop false names: the winner must
     * beat the runner-up by [MIN_MARGIN], and the recognizer requires the same identity to
     * win on several consecutive frames before anything is spoken.
     */
    const val MATCH_THRESHOLD = 0.62f

    /**
     * How far ahead of the runner-up the winner must be. When two enrolled people score
     * nearly the same, the honest answer is "I'm not sure" — saying the wrong name is
     * worse for a blind user than saying nothing.
     */
    const val MIN_MARGIN = 0.05f

    data class Match(val name: String, val similarity: Float)

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "Embedding size mismatch: ${a.size} vs ${b.size}" }
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom <= 0f) 0f else dot / denom
    }

    /**
     * Finds the best-matching enrolled person for a live embedding, or null when nobody
     * clears [MATCH_THRESHOLD] or when the top two people are too close to call
     * (see [MIN_MARGIN]). Each person is scored by their BEST enrolled shot — people are
     * enrolled from several angles precisely so one of them lines up with how the camera
     * sees them now; averaging would dilute that.
     */
    fun bestMatch(embedding: FloatArray, gallery: List<EnrolledPerson>): Match? {
        // Best score per person, then compare people (not raw shots) for the margin test.
        val perPerson = gallery.mapNotNull { person ->
            val best = person.embeddings
                .filter { it.size == embedding.size }
                .maxOfOrNull { cosineSimilarity(embedding, it) }
            if (best == null) null else person.name to best
        }.sortedByDescending { it.second }

        val (name, score) = perPerson.firstOrNull() ?: return null
        if (score < MATCH_THRESHOLD) return null
        val runnerUp = perPerson.getOrNull(1)?.second ?: -1f
        if (score - runnerUp < MIN_MARGIN) return null
        return Match(name, score)
    }
}

/** One enrolled person: display name + the embeddings of their enrollment shots. */
data class EnrolledPerson(val name: String, val embeddings: List<FloatArray>)
