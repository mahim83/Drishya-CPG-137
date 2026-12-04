package com.example.drishya.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * These call the REAL classifier.
 *
 * The tests this replaces kept their own copies of the regexes, because classification lived
 * inside an Android class that needed a Context. Copies drift, and a suite that only tests
 * its own mirrors passes just as happily while production is broken — which is exactly what
 * happened: four patterns in the shipped code were written with "\b" instead of "\\b", which
 * in a Kotlin string is the BACKSPACE character, so they required a control character to be
 * spoken and could never match. The mirrors had them written correctly, so the tests were
 * green the entire time those commands were dead.
 */
class IntentClassifierTest {

    private fun classify(text: String) = IntentClassifier.classify(text)

    // ── The four commands that were dead in production ──

    @Test
    fun `next option is recognised`() {
        // The app tells users "Say, next option, for a different one" — a phrase that could
        // not work, because its pattern demanded a literal backspace character.
        for (phrase in listOf(
            "next option", "next one", "another place", "not that one",
            "different one", "somewhere else"
        )) {
            assertEquals(phrase, "NEXT_OPTION", classify(phrase))
        }
    }

    @Test
    fun `indoor and outdoor mode overrides are recognised`() {
        assertEquals("MODE_OUTDOOR", classify("I'm outside"))
        assertEquals("MODE_OUTDOOR", classify("outdoor mode"))
        assertEquals("MODE_INDOOR", classify("I am inside"))
        assertEquals("MODE_INDOOR", classify("indoor mode"))
        assertEquals("MODE_AUTO", classify("automatic mode"))
    }

    // ── Map recording: the destructive/safe pair ──

    @Test
    fun `stop mapping saves, it does not throw the walk away`() {
        assertEquals("FINISH_MAPPING", classify("stop mapping"))
        assertEquals("FINISH_MAPPING", classify("stop the recording"))
        assertEquals("FINISH_MAPPING", classify("stop the map"))
    }

    @Test
    fun `only explicitly destructive words discard`() {
        for (phrase in listOf(
            "discard the map", "cancel the recording", "abort mapping",
            "delete the map", "forget the recording"
        )) {
            assertEquals("$phrase should discard", "CANCEL_MAPPING", classify(phrase))
        }
    }

    @Test
    fun `every done-with-it phrasing commits the map`() {
        for (phrase in listOf(
            "finish mapping", "end the recording", "save the map",
            "complete mapping", "done with the map",
            // Inflected and possessive forms. Each of these used to miss the pattern and
            // fall through to the recording's name-anything fallback, so the phrase was
            // recorded as a ROOM instead of saving — reported from the field as "it says
            // back at bedroom, loop closed" when the user meant to finish.
            "i finished mapping", "finished mapping", "save my map",
            "save this map", "save mappings", "stop my recording"
        )) {
            assertEquals("$phrase should save", "FINISH_MAPPING", classify(phrase))
        }
    }

    @Test
    fun `any tense of a finish or discard verb still works`() {
        // Spelling out whole words meant every unlisted inflection fell through to
        // "didn't catch that" while the recording stayed open. The noun says the phrase is
        // about the map; the verb only has to start with the right stem.
        for (phrase in listOf(
            "saved mapping", "saving mapping", "finishing mapping", "stopped mapping",
            "ending the recording", "completing the map", "mapping done", "map saved"
        )) {
            assertEquals("$phrase should save", "FINISH_MAPPING", classify(phrase))
        }
        for (phrase in listOf(
            "discarded mapping", "deleting mapping", "throw away the mapping"
        )) {
            assertEquals("$phrase should discard", "CANCEL_MAPPING", classify(phrase))
        }
    }

    @Test
    fun `the stem fallback does not fire on ordinary speech`() {
        // Stems match the START of a word, so "friend" is not "end" and "send" is not
        // "end" — a substring test here would have turned normal talk into map commands.
        assertEquals("UNKNOWN", classify("my friend is here"))
        assertEquals("UNKNOWN", classify("send the map later"))
        // And starting a recording must not be read as finishing one.
        assertEquals("START_MAPPING", classify("start mapping"))
        assertEquals("START_MAPPING", classify("start recording"))
        assertEquals("MAPPING_STATUS", classify("am i mapping"))
    }

    @Test
    fun `naming a room is never mistaken for saving the map`() {
        // The determiner may only sit immediately before the map noun, so a genuine mark
        // that happens to start with "save" still marks.
        for (phrase in listOf(
            "save this as the bedroom", "mark bedroom", "this is the kitchen",
            "call this the garden"
        )) {
            assertNotEquals("$phrase must not finish", "FINISH_MAPPING", classify(phrase))
        }
    }

    @Test
    fun `a garbled recording command is not written into the map as a room`() {
        // "mapping"/"recording" never name a room, so an unresolved phrase carrying one is
        // a misheard command. Marking it would add a junk room AND — standing where the
        // user just marked — answer "back at bedroom, loop closed" on a still-open walk.
        val token = IntentClassifier.classifyInState(
            "mapping please",
            ConversationState.MAPPING
        )
        assertEquals("MAPPING_COMMAND_UNCLEAR", token)

        // Marking takes the keyword; the bare name does not reach the map.
        assertTrue(
            IntentClassifier.classifyInState("mark bedroom", ConversationState.MAPPING)
                .startsWith(IntentClassifier.MARK_PLACE_PREFIX)
        )
        assertFalse(
            IntentClassifier.classifyInState("bedroom", ConversationState.MAPPING)
                .startsWith(IntentClassifier.MARK_PLACE_PREFIX)
        )
    }

    @Test
    fun `starting is never confused with stopping`() {
        assertEquals("START_MAPPING", classify("start mapping"))
        assertEquals("START_MAPPING", classify("begin the map"))
        assertEquals("START_MAPPING", classify("map this building"))
    }

    @Test
    fun `asking about state does not change it`() {
        assertEquals("MAPPING_STATUS", classify("am I recording"))
        assertEquals("MAPPING_STATUS", classify("am I mapping"))
        assertEquals("MAPPING_STATUS", classify("how many places"))
        assertEquals("MAPPING_STATUS", classify("what have I marked"))
    }

    @Test
    fun `undo is recognised after an accidental discard`() {
        assertEquals("UNDO_CANCEL_MAPPING", classify("undo"))
        assertEquals("UNDO_CANCEL_MAPPING", classify("restore the recording"))
        assertEquals("UNDO_CANCEL_MAPPING", classify("bring it back"))
    }

    @Test
    fun `marking carries the place name with its casing`() {
        assertEquals("${IntentClassifier.MARK_PLACE_PREFIX}Kitchen", classify("mark the Kitchen"))
        assertEquals("${IntentClassifier.MARK_PLACE_PREFIX}Main Hall", classify("this is the Main Hall"))
    }

    // ── Destinations ──

    @Test
    fun `navigation phrasing yields the place name`() {
        assertEquals("${IntentClassifier.PLACE_QUERY_PREFIX}pharmacy", classify("take me to the pharmacy"))
        assertEquals(
            "${IntentClassifier.PLACE_QUERY_PREFIX}Connaught Place",
            classify("navigate to Connaught Place")
        )
        assertEquals(
            "${IntentClassifier.PLACE_QUERY_PREFIX}railway station",
            classify("go to the railway station")
        )
    }

    @Test
    fun `all the ways of asking to go somewhere reach the same intent`() {
        // Recognition is unreliable enough without the user also having to guess the verb.
        for (phrase in listOf(
            "take me to Apollo Pharmacy",
            "navigate to Apollo Pharmacy",
            "directions to Apollo Pharmacy",
            "walk to Apollo Pharmacy",
            "guide me to Apollo Pharmacy"
        )) {
            assertEquals(
                phrase,
                "${IntentClassifier.PLACE_QUERY_PREFIX}Apollo Pharmacy",
                classify(phrase)
            )
        }
    }

    @Test
    fun `original capitalization is preserved for better place matching`() {
        val result = classify("navigate to Connaught Place")
            .removePrefix(IntentClassifier.PLACE_QUERY_PREFIX)
        assertEquals("Connaught Place", result)
        assertTrue("search works far better on mixed case", result.any { it.isLowerCase() })
    }

    @Test
    fun `trailing punctuation is stripped`() {
        assertEquals("${IntentClassifier.PLACE_QUERY_PREFIX}pharmacy", classify("take me to the pharmacy."))
        assertEquals("${IntentClassifier.PLACE_QUERY_PREFIX}hospital", classify("walk to the hospital?"))
    }

    @Test
    fun `wanting to travel without naming a place asks rather than fails`() {
        // The old pipeline answered "I did not understand" to these, which was untrue and
        // was the most confusing thing it did: the user HAD been understood.
        for (phrase in listOf("navigate", "take me somewhere", "give me directions", "take me to")) {
            assertEquals(phrase, IntentClassifier.NAVIGATE_NO_TARGET, classify(phrase))
        }
    }

    @Test
    fun `ordinary unintelligible speech is still unknown`() {
        assertEquals(IntentClassifier.UNKNOWN, classify("mumble mumble"))
        assertEquals(IntentClassifier.UNKNOWN, classify("cafe one hundred"))
    }

    // ── List selection ──

    @Test
    fun `a numbered choice is understood`() {
        assertEquals("${IntentClassifier.PICK_RESULT_PREFIX}2", classify("number two"))
        assertEquals("${IntentClassifier.PICK_RESULT_PREFIX}2", classify("number 2"))
        assertEquals("${IntentClassifier.PICK_RESULT_PREFIX}3", classify("option three"))
        assertEquals("${IntentClassifier.PICK_RESULT_PREFIX}1", classify("the first one"))
        assertEquals("${IntentClassifier.PICK_RESULT_PREFIX}2", classify("the second one"))
    }

    @Test
    fun `a bare number is NOT treated as a selection`() {
        // Silently picking the wrong destination is worse than asking again.
        assertFalse(classify("two").startsWith(IntentClassifier.PICK_RESULT_PREFIX))
        assertFalse(classify("take me to platform 2").startsWith(IntentClassifier.PICK_RESULT_PREFIX))
        assertFalse(classify("take me to sector 17 market").startsWith(IntentClassifier.PICK_RESULT_PREFIX))
    }

    // ── Control ──

    @Test
    fun `every way of saying stop means stop`() {
        for (phrase in listOf("stop", "cancel", "halt", "never mind", "shut up", "forget it")) {
            assertEquals(phrase, "STOP", classify(phrase))
        }
    }

    @Test
    fun `stop going somewhere cancels rather than re-navigating`() {
        assertEquals("STOP", classify("stop going to the washroom"))
    }

    @Test
    fun `every way of asking for a repeat is recognised`() {
        for (phrase in listOf("repeat", "say that again", "what did you say", "pardon")) {
            assertEquals(phrase, "REPEAT", classify(phrase))
        }
    }

    @Test
    fun `silencing objects does not silence the microphone or the route`() {
        assertEquals("MUTE_OBJECTS", classify("stop object detection"))
        assertEquals("MUTE_OBJECTS", classify("no more obstacle alerts"))
        assertEquals("PAUSE_LISTENING", classify("stop listening"))
        assertNotEquals("STOP", classify("stop object detection"))
        assertNotEquals("STOP", classify("stop listening"))
    }

    @Test
    fun `map and route questions are recognised`() {
        assertEquals("NEXT_TURN", classify("what's next"))
        assertEquals("NEXT_TURN", classify("next turn"))
        assertEquals("FACING", classify("which way am I facing"))
        assertEquals("NEARBY", classify("what's nearby"))
        // "How far" is about the ROUTE; "where am I" is about the user's own position.
        // They were the same token, and the shared answer said "no navigation is active"
        // to someone asking where they were — which is not an answer to that question.
        assertEquals("HOW_FAR", classify("how far"))
        assertEquals("HOW_FAR", classify("how much further"))
        assertEquals("WHERE_AM_I", classify("where am I"))
        assertEquals("WHERE_AM_I", classify("what's my location"))
        assertEquals("WHERE_AM_I", classify("where are we"))
        assertEquals("MAP_RECENTER", classify("recentre map"))
        assertEquals("MAP_RECENTER", classify("recenter the map"))
        assertEquals("MAP_ZOOM_IN", classify("zoom in"))
    }

    @Test
    fun `reading text is not mistaken for object detection`() {
        for (phrase in listOf("read text", "read this", "what does this say", "read the sign")) {
            assertEquals(phrase, "READ_TEXT", classify(phrase))
        }
        assertEquals("WHAT_IS_IN_FRONT", classify("what is in front of me"))
    }

    @Test
    fun `asking about the scene asks for a full description`() {
        for (phrase in listOf(
            "what scene is in front of me",
            "what's the scene in front of me",
            "describe the scene",
            "describe my surroundings",
            "describe what's around me",
            "what do you see",
            "what can you see",
            "what am I looking at"
        )) {
            assertEquals(phrase, "DESCRIBE_SCENE", classify(phrase))
        }
    }

    @Test
    fun `scene questions do not swallow the neighbouring commands`() {
        // Nearby PLACES, faces and the quick object check keep their own meaning.
        assertEquals("NEARBY", classify("what's around me"))
        assertEquals("WHO_IS_THERE", classify("who is in front of me"))
        assertEquals("WHAT_IS_IN_FRONT", classify("what is in front of me"))
        assertEquals("READ_TEXT", classify("read the sign"))
    }

    @Test
    fun `describing the scene is a command, never a destination`() {
        assertTrue(IntentClassifier.COMMAND_TOKENS.contains("DESCRIBE_SCENE"))
    }

    // ── The name, said again after "Yes?" ──

    @Test
    fun `saying the name again after Yes is the name, not gibberish`() {
        // Field log: "Yes?" → user says "hey Drishya" → "Sorry, say that again." → user says
        // "Drishya" → "I still didn't catch that." The command session (no wake word needed)
        // never recognised the wake word itself, so repeating it read as noise.
        for (phrase in listOf("hey Jarvis", "Jarvis", "hey Jarvis.", "hi Jarvis")) {
            assertEquals(phrase, "WAKE_WORD_ONLY", IntentClassifier.resolveToken(phrase, requireWakeWord = false))
        }
    }

    @Test
    fun `a command said with the name after Yes still works`() {
        assertEquals(
            "WASHROOM",
            IntentClassifier.resolveToken("hey Jarvis take me to the washroom", requireWakeWord = false)
        )
    }

    // ── Describing the scene only when asked ──

    @Test
    fun `conversation that merely mentions detecting or objects does not describe the scene`() {
        // Field log, 29 Nov: both of these were overheard during a command session and each
        // started a full AI scene description nobody asked for.
        for (heard in listOf(
            "ise bol kya Agar Ham Kuchh yah bol raha hun reply de raha hun aur bich Mein Kuchh book detect Ho Jaaye",
            "object detection",
            "description bhi chal raha hai",
            "the car ahead of us was slow yesterday and we were late for the meeting",
            "I kept the object in front of the door last night"
        )) {
            val token = classify(heard)
            assertFalse(heard, token == "WHAT_IS_IN_FRONT" || token == "DESCRIBE_SCENE")
        }
    }

    @Test
    fun `real requests about what is ahead still work`() {
        for (asked in listOf("what is in front of me", "what's in front", "what's ahead", "what is ahead of me",
                "any obstacles ahead", "is there anything in front of me")) {
            assertEquals(asked, "WHAT_IS_IN_FRONT", classify(asked))
        }
    }

    // ── The general assistant ──

    @Test
    fun `general questions go to the assistant with their own wording`() {
        for (q in listOf(
            "Who is the Prime Minister of India",
            "what is the news today",
            "tell me a joke",
            "explain how vaccines work",
            "how many people live in Mumbai",
            "who won the cricket match yesterday",
            // Field log, Dec 2026: heard word-perfect, answered "Sorry, say that again".
            "tell something about India and Pakistan war",
            "something about India and Pakistan war",
            "tell us about the Taj Mahal",
            "information about diabetes",
            "let me know the weather tomorrow"
        )) {
            assertEquals(q, "${IntentClassifier.ASK_PREFIX}$q", classify(q))
        }
    }

    @Test
    fun `questions about the user's surroundings and route stay commands`() {
        assertEquals("WHO_IS_THERE", classify("who is in front of me"))
        assertEquals("WHO_IS_THERE", classify("who's there"))
        assertEquals("WHO_IS_THERE", classify("who is coming"))
        assertEquals("WHERE_AM_I", classify("where am I"))
        assertEquals("HOW_FAR", classify("how far is it"))
        assertEquals("WHAT_IS_IN_FRONT", classify("what is in front of me"))
        assertEquals("READ_TEXT", classify("what does this say"))
        assertTrue(classify("take me to the pharmacy").startsWith(IntentClassifier.PLACE_QUERY_PREFIX))
    }

    @Test
    fun `statements and noise are still not questions`() {
        assertEquals("UNKNOWN", classify("my friend is here"))
        assertEquals(IntentClassifier.UNKNOWN, classify("mumble mumble"))
    }

    @Test
    fun `an assistant question is never mistaken for a destination`() {
        assertFalse(IntentClassifier.isDestination("${IntentClassifier.ASK_PREFIX}tell me a joke"))
    }

    @Test
    fun `a question after the wake word reaches the assistant without the name`() {
        assertEquals(
            "${IntentClassifier.ASK_PREFIX}who won the cricket match",
            IntentClassifier.resolveToken("hey Jarvis who won the cricket match", requireWakeWord = true)
        )
    }

    @Test
    fun `rooms are matched before the broad exit words`() {
        // "route to washroom" used to match EXIT, because "route" contains "out".
        assertEquals("WASHROOM", classify("route to washroom"))
        assertEquals("WASHROOM", classify("take me to the toilet"))
        assertEquals("STAIRS", classify("where are the stairs"))
        assertEquals("EXIT", classify("take me to the exit"))
    }

    @Test
    fun `recognizer near-misses are absorbed by fuzzy matching`() {
        assertEquals("WASHROOM", classify("bassroom"))
        assertEquals("GARDEN", classify("gordon"))
    }


    @Test
    fun `a destination request is not mistaken for a map question`() {
        // "take me to the market" must stay a journey, not become a camera command.
        assertEquals(
            "${IntentClassifier.PLACE_QUERY_PREFIX}market",
            classify("take me to the market")
        )
    }


    // ── "Start recording" walked the user to a staircase ──

    @Test
    fun `every way of asking to record a map starts a recording`() {
        // "RECORDING" was missing from the pattern's object group, so "start recording"
        // matched nothing, fell through the whole table, and was fuzzy-matched to STAIRS.
        for (phrase in listOf(
            "start mapping", "start recording", "start the recording",
            "begin recording", "record the map", "start a map", "create a map"
        )) {
            assertEquals(phrase, "START_MAPPING", classify(phrase))
        }
    }

    @Test
    fun `a command word is never reinterpreted as a place to walk to`() {
        // "START" sits exactly 2 edits from "STAIRS", which was the fuzzy matcher's entire
        // tolerance. A blind user saying "start" was guided toward a staircase — a fall
        // hazard, not merely a wrong answer.
        assertNotEquals("STAIRS", classify("start"))
        assertNotEquals("STAIRS", classify("starts"))
        assertNotEquals("STAIRS", classify("start recording"))
    }

    @Test
    fun `a misheard start still reaches mapping when the noun is unambiguous`() {
        // The recogniser really does return "stairs mapping" for "start mapping". Nobody
        // asks to navigate to a room called that.
        assertEquals("START_MAPPING", classify("stairs mapping"))
        assertEquals("START_MAPPING", classify("stars mapping"))
        assertEquals("START_MAPPING", classify("stairs recording"))
    }

    @Test
    fun `the rescue can never turn a destructive command into a start`() {
        // Ordering guard: finish and discard are matched BEFORE the mishear rescue, so a
        // garbled "discard mapping" can never be rescued into starting a fresh recording
        // over the top of the one it was about to destroy.
        assertEquals("FINISH_MAPPING", classify("stop mapping"))
        assertEquals("CANCEL_MAPPING", classify("discard mapping"))
        assertEquals("CANCEL_MAPPING", classify("abort recording"))
    }

    @Test
    fun `real room names still resolve`() {
        assertEquals("STAIRS", classify("stairs"))
        assertEquals("STAIRS", classify("take me to the stairs"))
        // And the genuine near-misses the fuzzy pass exists for keep working.
        assertEquals("GARDEN", classify("gordon"))
        assertEquals("WASHROOM", classify("bassroom"))
    }

    // ── Wake word ──

    @Test
    fun `the wake word survives the recognizer mangling it`() {
        for (heard in listOf("hey jarvis", "hey Jarvis.", "ok jarvis", "hey jarves", "hey jervis", "hi jarwis")) {
            assertTrue(heard, IntentClassifier.containsWakeWord(heard))
        }
    }

    @Test
    fun `Drishya is no longer the wake word`() {
        // The wake word is "Hey Jarvis" (the on-device engine's model). The old name must not
        // wake the recogniser paths either, or the two ways in would disagree.
        assertFalse(IntentClassifier.containsWakeWord("hey drishya"))
        assertEquals(
            "NO_WAKE_WORD",
            IntentClassifier.resolveToken("hey Drishya take me to the pharmacy", requireWakeWord = true)
        )
    }

    @Test
    fun `nearby words do not false-wake the app`() {
        for (heard in listOf("Travis", "the harvest is good", "customer service", "a jar of jam", "Davis")) {
            assertFalse(heard, IntentClassifier.containsWakeWord(heard))
        }
    }

    @Test
    fun `the command after the wake word is what gets classified`() {
        assertEquals(
            "${IntentClassifier.PLACE_QUERY_PREFIX}Apollo Pharmacy",
            IntentClassifier.resolveToken("hey Jarvis take me to Apollo Pharmacy", requireWakeWord = true)
        )
    }

    @Test
    fun `the wake word alone asks what the user wants`() {
        assertEquals(
            "WAKE_WORD_ONLY",
            IntentClassifier.resolveToken("hey Jarvis", requireWakeWord = true)
        )
        assertEquals(
            "WAKE_WORD_ONLY",
            IntentClassifier.resolveToken("hey Jarvis please", requireWakeWord = true)
        )
    }

    @Test
    fun `speech not addressed to Drishya is ignored`() {
        assertEquals(
            "NO_WAKE_WORD",
            IntentClassifier.resolveToken("take me to the pharmacy", requireWakeWord = true)
        )
    }

    @Test
    fun `mapping commands skip the wake word while recording`() {
        // During a recording the user is walking their home naming rooms; demanding
        // "Hey Drishya" at every doorway doubled the time to mark a place.
        assertEquals(
            "FINISH_MAPPING",
            IntentClassifier.resolveToken("stop mapping", requireWakeWord = true, mappingMode = true)
        )
        // But a route command still needs addressing, so overheard talk can't cancel a walk.
        assertEquals(
            "NO_WAKE_WORD",
            IntentClassifier.resolveToken("stop", requireWakeWord = true, mappingMode = true)
        )
    }

    @Test
    fun `a greeting plus a mangled name is answered rather than ignored`() {
        for (phrase in listOf("hey jarvish", "hello jaarvis", "ok jarviss")) {
            assertNotEquals(
                "$phrase should be answered",
                "NO_WAKE_WORD",
                IntentClassifier.resolveToken(phrase, requireWakeWord = true)
            )
        }
    }

    @Test
    fun `a greeting to somebody else is still ignored`() {
        for (phrase in listOf("hey travis", "hey davis", "hello marvin", "hey harvey", "hey drishya")) {
            assertEquals(
                "$phrase must not wake",
                "NO_WAKE_WORD",
                IntentClassifier.resolveToken(phrase, requireWakeWord = true)
            )
        }
    }

    // ── Field log, Dec 2026 ──

    @Test
    fun `while recording, a mark with its first sound clipped still marks`() {
        for ((heard, name) in listOf("Ark kitchen" to "kitchen", "marg bedroom" to "bedroom",
                                     "Mart the library" to "library", "marks washroom" to "washroom")) {
            assertEquals(heard, "${IntentClassifier.MARK_PLACE_PREFIX}$name",
                IntentClassifier.resolveToken(heard, requireWakeWord = true, mappingMode = true))
        }
    }

    @Test
    fun `outside a recording, ark or mart never marks anything`() {
        assertEquals("NO_WAKE_WORD", IntentClassifier.resolveToken("Ark kitchen", requireWakeWord = true))
        assertEquals("NO_WAKE_WORD", IntentClassifier.resolveToken("mart near me", requireWakeWord = true))
    }

    @Test
    fun `a misheard mark that is really a recording command is not a place`() {
        assertEquals(null, IntentClassifier.misheardMarkName("ark recording"))
    }

    @Test
    fun `front of me with its start clipped still asks what is in front`() {
        assertEquals("WHAT_IS_IN_FRONT", classify("front of me"))
        assertEquals("WHAT_IS_IN_FRONT", classify("in front of me"))
    }

    @Test
    fun `objects go to the on-device model, scenes go to the AI`() {
        for (q in listOf("what object is in front of me", "what objects are in front of me",
                         "what is in front of me", "what objects are around", "detect objects",
                         // Field log, 4 Dec 2026: the "what" clipped off.
                         "object is in front of me", "objectives in front of me")) {
            assertEquals(q, "WHAT_IS_IN_FRONT", classify(q))
        }
        for (q in listOf("what scene is in front of me", "describe the scene", "what do you see")) {
            assertEquals(q, "DESCRIBE_SCENE", classify(q))
        }
    }
}
