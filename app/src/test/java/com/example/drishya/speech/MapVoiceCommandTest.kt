package com.example.drishya.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Everything the outdoor map shows must be reachable without seeing it — the screen is for
 * a sighted helper, the questions here are for the person the app is actually for.
 *
 * The selection rule gets the most attention: choosing the wrong search result sends
 * someone walking to the wrong building, and it does it confidently.
 */
class MapVoiceCommandTest {

    private val ordinals = mapOf(
        "FIRST" to 1, "SECOND" to 2, "THIRD" to 3, "FOURTH" to 4, "FIFTH" to 5,
        "ONE" to 1, "TWO" to 2, "THREE" to 3, "FOUR" to 4, "FIVE" to 5
    )

    /** Mirrors VoiceIntentManager.extractResultChoice. */
    private fun choice(text: String): Int? {
        val upper = text.uppercase()
        val match = Regex(
            "\\b(?:NUMBER|OPTION|RESULT|CHOICE)\\s+(\\d+|${ordinals.keys.joinToString("|")})\\b" +
                "|\\bTHE\\s+(${ordinals.keys.joinToString("|")})\\s+ONE\\b"
        ).find(upper) ?: return null
        val token = match.groupValues.drop(1).firstOrNull { it.isNotBlank() } ?: return null
        return token.toIntOrNull() ?: ordinals[token]
    }

    @Test
    fun `a numbered choice is understood`() {
        assertEquals(2, choice("number two"))
        assertEquals(2, choice("number 2"))
        assertEquals(3, choice("option three"))
        assertEquals(1, choice("result one"))
    }

    @Test
    fun `an ordinal choice is understood`() {
        assertEquals(1, choice("the first one"))
        assertEquals(2, choice("the second one"))
        assertEquals(3, choice("the third one"))
    }

    @Test
    fun `a bare number is NOT treated as a selection`() {
        // "two" alone is far more often a mis-hear or part of a place name. Picking a
        // destination from it would be a confident wrong answer.
        assertNull(choice("two"))
        assertNull(choice("take me to platform 2"))
        assertNull(choice("shop 5"))
    }

    @Test
    fun `place names containing numbers are left alone`() {
        assertNull(choice("take me to sector 17 market"))
        assertNull(choice("cafe one hundred"))
    }

    // ── The map questions ──

    private val nextTurn = Regex(
        "\\b(NEXT (TURN|DIRECTION|STEP|INSTRUCTION)|WHAT'?S NEXT" +
            "|WHAT DO I DO( NOW)?|WHICH WAY (DO I GO|NOW))\\b"
    )
    private val facing = Regex(
        "\\b((WHICH|WHAT) (WAY|DIRECTION) (AM I|IM) FACING|WHICH WAY AM I POINTING" +
            "|WHAT'?S MY (HEADING|DIRECTION)|AM I FACING)\\b"
    )
    private val nearby = Regex(
        "\\b(WHAT'?S (NEARBY|AROUND|CLOSE BY)|WHAT IS (NEARBY|AROUND)" +
            "|(ANYTHING|PLACES) (NEARBY|AROUND))\\b"
    )
    private val recenter =
        Regex("\\b((RE)?C[EN]NT(ER|RE) (THE )?MAP|CENTRE ON ME|CENTER ON ME|FOLLOW ME)\\b")

    private fun matches(r: Regex, s: String) = r.containsMatchIn(s.uppercase())

    @Test
    fun `asking for the next turn is recognised`() {
        for (phrase in listOf(
            "what's next", "next turn", "next direction", "what do I do now", "which way do I go"
        )) {
            org.junit.Assert.assertTrue(phrase, matches(nextTurn, phrase))
        }
    }

    @Test
    fun `asking which way you face is recognised`() {
        for (phrase in listOf(
            "which way am I facing", "what direction am I facing", "what's my heading"
        )) {
            org.junit.Assert.assertTrue(phrase, matches(facing, phrase))
        }
    }

    @Test
    fun `asking what is nearby is recognised`() {
        for (phrase in listOf("what's nearby", "what's around", "places nearby")) {
            org.junit.Assert.assertTrue(phrase, matches(nearby, phrase))
        }
    }

    @Test
    fun `map camera commands are recognised, including both spellings`() {
        org.junit.Assert.assertTrue(matches(recenter, "recenter the map"))
        org.junit.Assert.assertTrue(matches(recenter, "recentre map"))
        org.junit.Assert.assertTrue(matches(recenter, "centre on me"))
        org.junit.Assert.assertTrue(matches(recenter, "follow me"))
    }

    @Test
    fun `a destination request is not mistaken for a map question`() {
        // "take me to the market" must stay a journey, not become a camera command.
        org.junit.Assert.assertFalse(matches(nextTurn, "take me to the market"))
        org.junit.Assert.assertFalse(matches(facing, "take me to the market"))
        org.junit.Assert.assertFalse(matches(recenter, "take me to the market"))
    }
}
