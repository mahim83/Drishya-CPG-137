package com.example.drishya.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Turning an AI scene description into what the user hears, and what they hear when the
 * description can't be had.
 */
class SceneReplyTest {

    @Test
    fun `large camera frames are scaled down for upload, keeping their shape`() {
        // 768 px on the long side: what "low detail" vision needs, and quick to upload.
        assertEquals(768 to 576, SceneReply.uploadSize(4000, 3000))
        assertEquals(432 to 768, SceneReply.uploadSize(1080, 1920))
    }

    @Test
    fun `small frames are sent as they are`() {
        assertEquals(640 to 480, SceneReply.uploadSize(640, 480))
    }

    @Test
    fun `picture-talk openings are dropped, the description is kept`() {
        assertEquals(
            "A busy street with a shop on your left.",
            SceneReply.forSpeech("The image shows a busy street with a shop on your left.")
        )
        assertEquals(
            "A corridor with a door ahead.",
            SceneReply.forSpeech("In this image, a corridor with a door ahead.")
        )
        assertEquals(
            "Two people walking toward you.",
            SceneReply.forSpeech("This photo shows two people walking toward you.")
        )
    }

    @Test
    fun `markdown and line breaks never reach the speaker`() {
        assertEquals(
            "A kitchen. A stove ahead. A sink on your right.",
            SceneReply.forSpeech("**A kitchen.**\n- A stove ahead.\n- A sink on your right.")
        )
    }

    @Test
    fun `an overlong description is cut at a sentence, not mid-word`() {
        val long = (1..40).joinToString(" ") { "Sentence number $it is here." }
        val spoken = SceneReply.forSpeech(long)
        assertTrue(spoken.length <= SceneReply.MAX_SPOKEN_CHARS)
        assertTrue(spoken, spoken.endsWith("."))
    }

    @Test
    fun `an empty description is not presented as one`() {
        assertEquals("", SceneReply.forSpeech("   "))
    }

    @Test
    fun `when the description fails, the object detector's view is offered instead`() {
        assertEquals(
            "I can't describe the scene right now, I'm offline. Nearest thing ahead: a chair, about 2 meters.",
            SceneReply.fallback(SceneReply.Reason.OFFLINE, nearestLabel = "chair", nearestMetres = 2.2f)
        )
    }

    @Test
    fun `the fallback says why, and says when nothing is detected either`() {
        val text = SceneReply.fallback(SceneReply.Reason.NOT_SIGNED_IN, nearestLabel = null, nearestMetres = null)
        assertEquals(
            "I can't describe the scene until you sign in to Drishya. I don't see any obstacles ahead.",
            text
        )
        assertFalse(SceneReply.fallback(SceneReply.Reason.NO_CAMERA, null, null).contains("offline"))
    }

    @Test
    fun `cloud errors map to what the user can do about them`() {
        assertEquals(SceneReply.Reason.OFFLINE, SceneReply.reasonFor(null)) // no network at all
        assertEquals(SceneReply.Reason.OFFLINE, SceneReply.reasonFor("UNAVAILABLE"))
        assertEquals(SceneReply.Reason.OFFLINE, SceneReply.reasonFor("DEADLINE_EXCEEDED"))
        assertEquals(SceneReply.Reason.QUOTA, SceneReply.reasonFor("RESOURCE_EXHAUSTED"))
        assertEquals(SceneReply.Reason.NOT_SIGNED_IN, SceneReply.reasonFor("UNAUTHENTICATED"))
        assertEquals(SceneReply.Reason.FAILED, SceneReply.reasonFor("INTERNAL"))
        assertEquals(SceneReply.Reason.FAILED, SceneReply.reasonFor("NOT_FOUND")) // function not deployed
    }
}
