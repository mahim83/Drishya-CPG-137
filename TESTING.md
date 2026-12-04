# Drishya: Voice Command Test Run

A step-by-step script for testing Drishya on a real phone. Each step is one thing to say and what Drishya should say back. Work through the rounds in order, tick each step that passes, and write down anything that doesn't (see [When a step fails](#when-a-step-fails)).

**How to say every command:** say "Hey Jarvis", wait for the beep and buzz, pause about one second, then say the command. Steps marked *(no wake word)* are answers to a question Drishya just asked, so say them straight away without "Hey Jarvis".

Exact wording can differ slightly (distances, place names, numbers). A step passes if the meaning matches and nothing important is missing.

## Before you start

- [ ] The current build is installed and Drishya is open. The notification shade shows Drishya's ongoing notification.
- [ ] Battery optimisation is off for Drishya (phone Settings → Apps → Drishya → Battery → Unrestricted). Without this, the phone can freeze Drishya silently.
- [ ] Signed in, with internet on. Rounds 3, 4, 5, 8 and 9 need it.
- [ ] The Hindi text-to-speech voice is installed (for step 3.2).
- [ ] At least one person's face is enrolled in the **PROFILE** tab, and that person is available for round 4.
- [ ] The **built-in demo map** is active (**MAP** tab → Map library → **Built-in demo map**).
- [ ] Phone volume is up. Optionally, start a log capture first (see [Capturing logs](#capturing-logs)).

### The demo map, for round 6

Round 6 walks the built-in demo map, so you need a real corridor laid out roughly like this. Mark the start with tape. Distances are in metres from the start.

```
                         ▲ forward
        Stairs ◄─ 4 m ──┤  10 m
                        │
                        ├── 4 m ─► Bedroom        8 m
                        │
      Washroom ◄─ 3 m ──┤  5 m
                        │
                        ├── 4 m ─► Drawing Room   3 m
                        │
                      LOBBY  (start: stand here facing forward)
                        │
                      Garden (6 m behind the start)
```

Indoor routes are measured from the way you face when the first route starts. **Always start round 6 standing at the Lobby mark, facing forward along the corridor.**

---

## Round 1 — Waking up (sitting down, indoors)

| # | Say | You should hear | ✓ |
|---|---|---|---|
| 1.1 | "Hey Jarvis" | A beep and a buzz straight away | ☐ |
| 1.2 | "Hey Jarvis", then say nothing for about 8 seconds | No words: a second beep (the mic reopens once). Say nothing again: it goes quiet and waits for "Hey Jarvis" | ☐ |
| 1.3 | "Hey Jarvis", then "Hey Jarvis" again after the beep | "Yes?", and it keeps listening. Then say "Stop" → "Okay." | ☐ |
| 1.4 | "Repeat" | The last thing Drishya said, word for word | ☐ |
| 1.5 | "How far?" | "No navigation is active. Say a destination to start." | ☐ |
| 1.6 | "What's next?" | "No navigation is active. Say a destination to start." | ☐ |
| 1.7 | Lock the screen, put the phone in a pocket. "Hey Jarvis", then "Repeat" | Beep, then the last line repeated. Everything must work with the screen off. | ☐ |

## Round 2 — Control and settings

| # | Say | You should hear | ✓ |
|---|---|---|---|
| 2.1 | "Stop object alerts" | "Object alerts off. I'll still guide you and tell you who's around. Say, start object alerts, to turn them back on." | ☐ |
| 2.2 | "Start object alerts" | "Object alerts on. I'll name things in front of you as you go." | ☐ |
| 2.3 | "I'm outside" | "Outdoor mode. Say a place and I'll walk you there." | ☐ |
| 2.4 | "I'm inside" | "Indoor mode." | ☐ |
| 2.5 | "Auto mode" | "I'll work out where you are automatically." | ☐ |
| 2.6 | "Stop listening" | "Okay, I've stopped listening. Press your headset button, or long-press volume down, when you want me again." | ☐ |
| 2.7 | "Hey Jarvis" | **Nothing.** No beep. Listening is paused. | ☐ |
| 2.8 | Long-press volume-down with Drishya open on screen (or press the headset button) | "Listening again." | ☐ |
| 2.9 | "Hey Jarvis" | The beep is back | ☐ |

## Round 3 — Reading text

Hold the phone at chest height, back camera pointing at the text, about 30–50 cm away.

| # | Point at | Say | You should hear | ✓ |
|---|---|---|---|---|
With internet, Google Cloud Vision reads the text. In airplane mode, the phone reads it itself. Steps 3.1–3.6 test Cloud Vision; 3.7–3.8 test the offline reader.

| # | Point at | Say | You should hear | ✓ |
|---|---|---|---|---|
| 3.1 | A printed English sign or page | "Read this" | "Reading text.", then "I can read this:" and the text (maybe "Still reading. One moment." first) | ☐ |
| 3.2 | A product package (milk, biscuits, medicine) | "What does this say?" | The words on the pack, in reading order | ☐ |
| 3.3 | A Hindi sign | "Read the sign" | The Hindi text in a Hindi voice | ☐ |
| 3.4 | A blank wall | "Read this" | "I can't find any clear text. Try moving the camera closer, or straight on." | ☐ |
| 3.5 | The English sign, from far away or at a steep angle | "Read this" | The text, or "I can only read part of this:" … "That's all that's clear." | ☐ |
| 3.6 | Time it: from the end of "read this" to the first word of the reading | — | Note the seconds: ____ (usually 1–3 s; if Cloud Vision fails, the phone reads instead) | ☐ |
| 3.7 | Turn on **airplane mode**, then point at the English sign | "Read this" | The text is still read, **without** a long wait. The phone reads it itself. | ☐ |
| 3.8 | Still in airplane mode, the Hindi sign | "What does this say?" | The Hindi text in a Hindi voice | ☐ |

Turn airplane mode **off** before round 4.

## Round 4 — Seeing and people

| # | Set up | Say | You should hear | ✓ |
|---|---|---|---|---|
| 4.0 | Point at a desk or room with a few objects | "What object is in front of me?" | Within about a second: "I can see …" naming up to 3 kinds of object with left / ahead / right. Works in airplane mode too. | ☐ |
| 4.1 | Point at a room with furniture | "What scene is in front of me?" | "Looking.", then a description of the whole view (within about 5 s, or "Still looking. One moment.") | ☐ |
| 4.2 | Nobody in front of the camera | "Who's there?" | "I don't see anyone in front of you." | ☐ |
| 4.3 | The enrolled person stands 1–2 m in front of the camera | "Who's there?" | Their name | ☐ |
| 4.4 | The enrolled person walks into view (don't ask anything) | — | Their name, said on its own, without cutting off other speech | ☐ |
| 4.5 | Phone held still at a desk, a chair and a laptop in view, no route running | — (wait 30 s) | **Silence.** Drishya should not name things nobody asked about. | ☐ |

## Round 5 — Questions for the AI assistant

| # | Say | You should hear | ✓ |
|---|---|---|---|
| 5.1 | "What's the weather tomorrow?" | An answer (maybe "One moment." first if it takes over 2.5 s) | ☐ |
| 5.2 | "And on Sunday?" (within 5 minutes) | An answer that follows on from 5.1 | ☐ |
| 5.3 | "Explain how a vaccine works" | A short spoken explanation (about 40 s at most) | ☐ |

## Round 6 — Indoor navigation (demo map, walking)

Stand on the Lobby mark, facing forward. Walk at a normal pace with the phone in your hand or chest pocket, camera facing forward.

| # | Say / do | You should hear | ✓ |
|---|---|---|---|
| 6.1 | "Take me to the washroom" | "Navigating to Washroom. Walk 5 meters forward." | ☐ |
| 6.2 | Walk forward | Something at the halfway point, then about 2 m before the turn: a warning of the left turn | ☐ |
| 6.3 | Reach the 5 m junction | "Turn left. 3 meters to Washroom." | ☐ |
| 6.4 | Keep walking straight past the turn **without** turning | A correction ("Turn left now" or "Wrong way…") — it must **not** say you've arrived | ☐ |
| 6.5 | Turn left and walk 3 m | "Arrived at Washroom." (or "You should be at Washroom now…") | ☐ |
| 6.6 | "Exit" | "Navigating to Lobby." and the first instruction back to the start | ☐ |
| 6.7 | Walk back to the Lobby mark | "Arrived at Lobby." (or "You should be at Lobby now…") | ☐ |
| 6.8 | Face forward again. "Take me to the toilet" | Same route as 6.1 ("toilet" is another name for Washroom) | ☐ |
| 6.9 | Halfway, say "How far?" | The distance left and the current instruction | ☐ |
| 6.10 | "What's next?" | The next turn and how far away it is | ☐ |
| 6.11 | While you walk, a helper slides a chair into your path about 1.5 m ahead | A hazard earcon and a warning, e.g. "Chair one meter ahead", cutting into guidance. **Then the guidance line it cut off is repeated.** | ☐ |
| 6.12 | A helper stands to the **side** of the corridor, not in your path | **Nothing** about them | ☐ |
| 6.13 | "Stop" | "Navigation stopped." | ☐ |
| 6.14 | Back at the Lobby, facing forward. "Bedroom" (just the room name) | "Navigating to Bedroom. Walk 8 meters forward." | ☐ |
| 6.15 | "Stop" | "Navigation stopped." | ☐ |

**Optional — help fix the step counter.** Every walk is recorded to a trace file on the phone. Stand still, then walk exactly **20 counted steps** in a straight line and stop. Write down the time, the step count, and how you carried the phone (hand / pocket / lanyard). These recordings are what's needed to fix the known step over-counting problem ([CLAUDE.md](CLAUDE.md), "Known issue"). See [Pulling trace files](#pulling-trace-files).

## Round 7 — Making a map by walking

> **This round replaces the active map.** Do it after round 6, and restore the demo map at the end (step 7.13).

Stand on the Lobby mark, facing forward. From step 7.2 until the end of the round, you don't need "Hey Jarvis".

| # | Say / do | You should hear | ✓ |
|---|---|---|---|
| 7.1 | "Hey Jarvis, start mapping" | "Recording. At each place say, mark, and its name." It must **not** start a route to the Stairs. | ☐ |
| 7.2 | Walk about 5 m. "Mark kitchen" *(no wake word)* | A chime, then "Kitchen, 5 meters." (roughly the distance you walked) | ☐ |
| 7.3 | "Washroom" *(no wake word)* | A soft pip only. No route starts while recording. | ☐ |
| 7.4 | Walk to another spot. "This is office" | "Office, … meters." | ☐ |
| 7.5 | "How many places?" | "Recording is on. 3 places so far:" and the names | ☐ |
| 7.6 | Walk back to where you said "kitchen". "Mark kitchen" | "Back at Kitchen. Loop closed." | ☐ |
| 7.7 | "Stop" | "Okay." Recording carries on. | ☐ |
| 7.8 | "Cancel mapping" | "Recording discarded. 3 places lost. Say undo if that was a mistake." | ☐ |
| 7.9 | "Undo" | The recording comes back | ☐ |
| 7.10 | "Finish mapping" | "Saved. 3 places. Now your active map." Drishya restarts for a moment. | ☐ |
| 7.11 | Back at the start, facing forward. "Hey Jarvis, take me to the kitchen" | A route to Kitchen on the new map | ☐ |
| 7.12 | "Stop" | "Navigation stopped." | ☐ |
| 7.13 | **Restore:** MAP tab → Map library → **Built-in demo map** → confirm | The demo map is active again | ☐ |

## Round 8 — Outdoors (outside, GPS and internet on)

Stand outside with a clear view of the sky and wait 20 seconds for GPS.

| # | Say | You should hear | ✓ |
|---|---|---|---|
| 8.1 | "Where am I?" | "You're near" and your address | ☐ |
| 8.2 | "Which way am I facing?" | A compass direction | ☐ |
| 8.3 | "What's nearby?" | "Looking around.", then up to 3 numbered places with distances, then "Say the number to go there." | ☐ |
| 8.4 | "Number two" *(no wake word)* | A route to the second place starts | ☐ |
| 8.5 | "Next option" | "Going to … instead." | ☐ |
| 8.6 | "Stop" | "Navigation stopped." | ☐ |
| 8.7 | "Take me to the nearest pharmacy" | "Looking for pharmacy.", "Going to …, … meters away.", "Finding a walking route…", then the first instruction | ☐ |
| 8.8 | Walk the route for at least one turn | A warning before the turn ("In 50 meters, turn left…"), then "Turn left now." Left/right, never north/south. | ☐ |
| 8.9 | Turn around and walk the wrong way for 20 m | "You're walking away from the route. Turn around." | ☐ |
| 8.10 | "Where am I?" | Your address or progress along the route | ☐ |
| 8.11 | "Stop" | "Navigation stopped." | ☐ |
| 8.12 | "Navigate" | "Where would you like to go?" | ☐ |
| 8.13 | Say nothing | It asks once more, then stops and tells you to say "Hey Jarvis" when ready | ☐ |

## Round 9 — Pocket test (the real use case)

Screen off, phone in a shirt pocket or on a lanyard, camera facing forward. Repeat these with no hands on the phone:

| # | Say | You should hear | ✓ |
|---|---|---|---|
| 9.1 | "Hey Jarvis" from normal speaking distance | Beep and buzz | ☐ |
| 9.2 | "Read this" (facing a sign) | The sign is read | ☐ |
| 9.3 | Indoors: "Take me to the washroom" and walk it | Guided to the Washroom as in round 6 | ☐ |
| 9.4 | Leave it idle for 10 minutes, then "Hey Jarvis" | It still wakes. If it doesn't, the phone has frozen Drishya (see "Before you start"). | ☐ |

---

## When a step fails

Write down:

1. The step number and the time (to the minute).
2. Exactly what you said.
3. Exactly what Drishya said, or "nothing".
4. Where you were, and how you held the phone.

If logs were being captured, note the time so the right lines can be found.

## Capturing logs

On a computer with `adb` (it comes with scrcpy or Android Studio) and the phone on the same Wi-Fi:

1. On the phone: Settings → Developer options → **Wireless debugging** → note the IP address and port.
2. Connect and start recording:

```
adb connect <ip>:<port>
adb logcat -c
adb logcat -s DrishyaVoice WakeWord NavService NavigationEngine IndoorRouter YoloObjectDetector OnDeviceOcr CloudVisionOcr SceneDescriber AndroidRuntime:E > drishya_test.log
```

3. Run the test. Press Ctrl+C to stop when finished.

`DrishyaVoice` shows every step of each voice command (wake, what was heard, how it was classified, what was said back). `WakeWord` shows the wake-word detector. `AndroidRuntime:E` catches crashes.

If `adb` lists the phone twice, add `-s <ip>:<port>` after `adb` in every command.

## Pulling trace files

Each walk is saved on the phone as a trace file named by its start time, e.g. `trace_20261204_002525.jsonl`. To list them and copy one to the computer:

```
adb shell run-as com.example.drishya ls files/traces
adb exec-out run-as com.example.drishya cat files/traces/trace_20261204_002525.jsonl > trace_20261204_002525.jsonl
```

Only the newest traces are kept, so pull the ones you need soon after the walk. Keep each file together with its step count and carry position.
