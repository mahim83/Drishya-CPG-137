<p align="center">
  <img src="app/src/main/res/drawable/drishya_logo.jpg" alt="Drishya — context-aware assistive navigation" width="360">
</p>

<h1 align="center">Drishya</h1>

<p align="center">
  <b>An AI-based, hands-free navigation assistant for blind and low-vision people.</b><br>
  Say <i>"Hey Jarvis"</i>, ask for a place, and Drishya walks you there out loud, warning you about what's in the way.
</p>

<p align="center">
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-2.3-7F52FF?logo=kotlin&logoColor=white">
  <img alt="Jetpack Compose" src="https://img.shields.io/badge/Jetpack%20Compose-UI-4285F4?logo=jetpackcompose&logoColor=white">
  <img alt="TensorFlow Lite" src="https://img.shields.io/badge/TensorFlow%20Lite-on--device-FF6F00?logo=tensorflow&logoColor=white">
  <img alt="Firebase" src="https://img.shields.io/badge/Firebase-backend-FFCA28?logo=firebase&logoColor=black">
</p>

---

Drishya ("vision" in Hindi) is an Android app for someone who can't look at a screen. It runs with the phone in a pocket or on a lanyard and talks to its user. The camera spots obstacles, faces and text. The app gives spoken turn-by-turn directions inside buildings and on the street, and it can build an indoor map from a walk or from a photo of a floor plan.

It was built as capstone project **CPG-137** by the [team listed below](#team).

<p align="center">
  <img src="docs/screenshots/navigation.jpg" alt="Indoor navigation: Turn left, 3 meters to Washroom, with a person detected 4.1 m ahead" width="170">
  &nbsp;
  <img src="docs/screenshots/outdoor-navigation.jpg" alt="Outdoor walking navigation: 314 m, continue to your destination, Nava Nalanda Central Library, 4 min" width="170">
  &nbsp;
  <img src="docs/screenshots/maps.jpg" alt="Map tab: build a map from a floor-plan photo or by walking" width="170">
  &nbsp;
  <img src="docs/screenshots/record-map.jpg" alt="Recording a map by walking: Entrance, kitchen, bedroom" width="170">
  &nbsp;
  <img src="docs/screenshots/sign-in.jpg" alt="Sign-in screen" width="170">
</p>
<p align="center"><sub>Indoor guidance with live obstacle detection · outdoor walking navigation · building maps · recording a map by walking · sign-in</sub></p>

## Contents

- [The problem](#the-problem)
- [What it does](#what-it-does)
- [Talking to Drishya](#talking-to-drishya)
- [Architecture](#architecture)
- [How each part works](#how-each-part-works)
  - [Wake word and voice commands](#1-wake-word-and-voice-commands)
  - [Speech: one voice, one gate](#2-speech-one-voice-one-gate)
  - [Seeing: obstacles, objects, faces, text](#3-seeing-obstacles-objects-faces-text)
  - [Indoor navigation](#4-indoor-navigation)
  - [Outdoor navigation](#5-outdoor-navigation)
  - [Building indoor maps](#6-building-indoor-maps)
  - [Cloud backend](#7-cloud-backend)
- [Security and privacy](#security-and-privacy)
- [Design principles](#design-principles)
- [Tech stack](#tech-stack)
- [Getting started](#getting-started)
- [Project structure](#project-structure)
- [Testing](#testing)
- [Results](#results)
- [Status and limitations](#status-and-limitations)
- [Further documentation](#further-documentation)
- [Team](#team)
- [Licence](#licence)

## The problem

A white cane finds what's at your feet, but it can't read a sign, tell you who just walked in, or say which corridor leads to the washroom. GPS apps help outdoors but assume you can see the screen, and they stop working at the building door. Drishya puts these jobs in one app that works by voice alone:

- **No screen.** Every interaction is spoken, and everything keeps working with the screen off.
- **Indoors and outdoors.** It switches between an indoor map and street routing.
- **Mostly on the phone.** Wake-word detection, obstacle detection, face recognition, offline text reading and indoor routing all run on the device. The network is used only where it adds something (street routes, cloud OCR, scene descriptions, general questions).

## What it does

| | |
|---|---|
| 🎙️ **Hands-free** | An on-device wake word ("Hey Jarvis") opens the mic. Listening for it needs no internet, and it works with the screen off. A headset button, the on-screen mic button, or a long press on volume-down also work. |
| 🚧 **Obstacle warnings** | A YOLOv8 model on the phone spots people, chairs, vehicles, bikes, benches, stop signs and other hazards and estimates their distance: *"Chair, 2 meters ahead."* |
| 🧭 **Indoor navigation** | Routes through a building's map and guides by counting steps: *"Walk 5 meters forward… Turn left. 3 meters to Washroom."* |
| 🗺️ **Outdoor navigation** | Finds a place by name or type (*"take me to the nearest pharmacy"*) and walks you there by street, with turns called by distance along the route. |
| 📖 **Reads text** | *"Read this"* reads signs and labels in **English and Hindi**: Google Cloud Vision when online, on-device ML Kit when offline. |
| 👀 **Describes the view** | *"What's in front of me?"* names the objects the phone sees, with no network call. *"Describe the scene"* gives a one- or two-sentence description from an AI model. |
| 🙋 **Recognises people** | Enrolled family and friends are announced by name as they approach. Face data never leaves the phone. |
| 🏗️ **Builds indoor maps** | Two ways: **walk the building** and say *"mark kitchen"* at each room, or **photograph a floor plan** and let the AI read it. |
| 💬 **Answers questions** | General questions (*"what is diabetes?"*) get short spoken answers. |
| 🌐 **Bilingual** | Speaks English and Hindi, and reads Latin and Devanagari text. |

## Talking to Drishya

Say **"Hey Jarvis"**, wait for the beep, then speak:

| You say | Drishya |
|---|---|
| "Take me to the washroom" | Plans a route on the indoor map and starts guiding |
| "Navigate to Connaught Place" · "Take me to the nearest pharmacy" | Searches for the place and starts street directions |
| "How far?" · "What's next?" · "Repeat" | Remaining distance, the next instruction, or the last thing it said |
| "Stop" | Stops speaking and ends the current route: *"Navigation stopped."* |
| "Where am I?" | Your position on the route, in the building, or your street address |
| "Read this" | Reads the text in front of the camera |
| "What's in front of me?" | Names the objects the camera sees, without a network call |
| "Describe the scene" | Describes the view in a sentence or two |
| "Stop object alerts" · "Start object alerts" | Turns spoken obstacle warnings off or on |
| "Start mapping" … "Mark kitchen" … "Finish mapping" | Builds an indoor map as you walk |
| "What is …?" · "Tell me something about …" | Short spoken answer to a general question |

The intent classifier accepts many phrasings of each command, including common speech-recognition mishearings collected from field logs. Every command, with the replies to expect, is in the **[User Guide](USER_GUIDE.md)**.

## Architecture

```mermaid
flowchart LR
    subgraph Inputs
        WW["Wake word<br/>(openWakeWord, on-device)"]
        MIC["Speech recogniser"]
        CAM["Camera"]
        SENS["Step counter · compass · GPS"]
    end

    subgraph Phone["On the phone (foreground service)"]
        IC["Intent classifier<br/>+ conversation state"]
        YOLO["YOLOv8n<br/>obstacles & objects"]
        FACE["Face recognition<br/>ML Kit + MobileFaceNet"]
        OCR["Text reading<br/>Cloud Vision → ML Kit fallback"]
        WM["World model"]
        AP["Announcer policy<br/>decides what's worth saying"]
        NAV["Navigation engine<br/>indoor A* · outdoor route tracking"]
        TTS["Speech queue → TTS<br/>English & Hindi"]
    end

    subgraph Cloud["Cloud"]
        FP["ingestFloorPlan<br/>floor plan → map"]
        SC["describeScene"]
        AS["askAssistant"]
        GAPI["Google Routes · Places ·<br/>Geocoding · Cloud Vision"]
    end

    WW --> MIC --> IC
    IC --> NAV
    IC --> OCR
    IC --> SC
    IC --> AS
    CAM --> YOLO --> WM
    CAM --> FACE --> WM
    CAM --> OCR
    SENS --> NAV
    NAV <--> GAPI
    OCR <--> GAPI
    WM --> AP --> TTS
    NAV --> TTS
    OCR --> TTS
    SC --> TTS
    AS --> TTS
```

**The foreground service is the app.** [`NavigationForegroundService`](app/src/main/java/com/example/drishya/core/NavigationForegroundService.kt) owns the microphone, speech, sensors, location, vision pipeline and navigation, so everything keeps running with the screen off and the phone in a pocket. The Compose screens (`MainActivity` and `ui/`) are a thin shell. They handle sign-in, permissions, map management and face enrolment, and they share state with the service through [`DrishyaState`](app/src/main/java/com/example/drishya/core/DrishyaState.kt).

## How each part works

### 1. Wake word and voice commands

- **Wake word.** [`wakeword/`](app/src/main/java/com/example/drishya/wakeword/) runs [openWakeWord](https://github.com/dscripka/openWakeWord) on the phone. Microphone audio goes through three small TensorFlow Lite models (mel-spectrogram → speech embedding → "Hey Jarvis" classifier). While Drishya is idle, no speech recogniser is running and nothing is sent anywhere.
  - *Why not "Hey Drishya"?* Field logs showed Android's speech recogniser rejecting the one-second word "Drishya" in most attempts. A dedicated on-device detector was far more reliable, and "Hey Jarvis" has a ready-trained model.
- **Command capture.** Once the wake word fires, Drishya beeps and opens Android's `SpeechRecognizer` for the command. If nothing is heard, it reopens the mic once with just a beep.
- **Understanding.** [`IntentClassifier`](app/src/main/java/com/example/drishya/voice/IntentClassifier.kt) maps the transcript to an intent (navigate, read, describe, where am I, mapping, people, question…). It is pure Kotlin and tested against real misheard phrases. [`ConversationState`](app/src/main/java/com/example/drishya/voice/ConversationState.kt) is a single state machine for follow-ups, such as answering *"Where do you want to go?"* without saying the wake word again.

### 2. Speech: one voice, one gate

Detectors **never speak directly**:

1. Detectors report what they see to a shared [`WorldModel`](app/src/main/java/com/example/drishya/announce/WorldModel.kt).
2. Five times a second, [`AnnouncerPolicy`](app/src/main/java/com/example/drishya/announce/AnnouncerPolicy.kt) picks **at most one** thing worth saying. It follows a fixed priority: a hazard in your path, then a known face, then the scene, then an unknown person approaching. Most of the time the right answer is to say nothing.
3. [`SpeechQueue`](app/src/main/java/com/example/drishya/voice/SpeechQueue.kt) orders everything spoken into priority lanes. A safety warning can interrupt anything, and nothing interrupts a safety warning. Whatever a warning cut off (an answer, a reading, a direction) is replayed afterwards.
4. [`SpeakerManager`](app/src/main/java/com/example/drishya/speech/SpeakerManager.kt) drives Android TextToSpeech in English and Hindi. Short sounds ([`EarconPlayer`](app/src/main/java/com/example/drishya/speech/EarconPlayer.kt)) replace words where a word would be chatter.

### 3. Seeing: obstacles, objects, faces, text

[`VisionManager`](app/src/main/java/com/example/drishya/vision/VisionManager.kt) runs the camera through CameraX and sends frames to each detector.

- **Obstacles and objects.** [`YoloObjectDetector`](app/src/main/java/com/example/drishya/vision/YoloObjectDetector.kt) runs YOLOv8n (80 COCO classes, 640 px input) with TensorFlow Lite. It reads the model's tensor metadata to configure itself.
  - **Distance:** hazard classes (person, chair, car, bench, bicycle and others) each have a known real-world height. A pinhole-camera formula turns the box height into an estimated distance.
  - **"What's in front of me?":** every class the model sees is kept, so [`ObjectInventory`](app/src/main/java/com/example/drishya/vision/ObjectInventory.kt) can answer on the phone, with no API call.
- **Faces.** ML Kit finds faces, and MobileFaceNet turns each one into an embedding. [`FaceMatcher`](app/src/main/java/com/example/drishya/vision/FaceMatcher.kt) compares it with the enrolled people, which are stored only on the phone ([`FaceStore`](app/src/main/java/com/example/drishya/vision/FaceStore.kt)). A person isn't named twice within a few seconds.
- **Reading text.** Online, [`CloudVisionOcr`](app/src/main/java/com/example/drishya/vision/CloudVisionOcr.kt) uses Google Cloud Vision document text detection with English and Hindi hints. Offline, [`OnDeviceOcr`](app/src/main/java/com/example/drishya/vision/OnDeviceOcr.kt) runs ML Kit's Latin and Devanagari recognisers side by side. [`OcrLayout`](app/src/main/java/com/example/drishya/vision/OcrLayout.kt) and [`SpokenText`](app/src/main/java/com/example/drishya/vision/SpokenText.kt) put the text in reading order and drop OCR noise before it is spoken.
- **Scene description.** [`SceneDescriber`](app/src/main/java/com/example/drishya/vision/SceneDescriber.kt) sends one frame to the `describeScene` Cloud Function, and only when asked.

### 4. Indoor navigation

- **Maps are graphs.** Each room or corridor junction is a node with `x`/`y` in metres from the entrance (+Y forward, +X right). Edges are walkable paths. Junction nodes are marked `hidden`, so they can be walked through but not chosen as a destination. A demo map ships in [`assets/indoor_map.json`](app/src/main/assets/indoor_map.json), and a user-built map replaces it.
- **Routing.** [`PathFinder`](app/src/main/java/com/example/drishya/navigation/PathFinder.kt) runs A* over the graph. [`IndoorRouter`](app/src/main/java/com/example/drishya/navigation/IndoorRouter.kt) turns the path into legs ("walk 5 meters forward", "turn left").
- **Tracking.** Indoors there is no GPS, so position comes from dead reckoning. [`StepDetectionCore`](app/src/main/java/com/example/drishya/core/StepDetectionCore.kt) counts steps from the accelerometer, and the compass provides heading. The countdown is spoken at milestones, not every metre.
- **Matching rooms by voice.** Rooms are found by name, by alias, or by a common synonym ("toilet" for "washroom"), and multi-word names such as "Room 103" work on user-built maps too.

### 5. Outdoor navigation

- **Finding places.** [`PlaceSearchProvider`](app/src/main/java/com/example/drishya/navigation/PlaceSearchProvider.kt) uses Google Places and Geocoding for names ("Connaught Place") and types ("nearest pharmacy").
- **Routing.** [`OutdoorRouteProvider`](app/src/main/java/com/example/drishya/navigation/OutdoorRouteProvider.kt) asks the Google Routes API for a walking route and falls back to OSRM.
- **Tracking.** [`RouteTracker`](app/src/main/java/com/example/drishya/navigation/RouteTracker.kt) snaps each GPS fix onto the route and emits events: turn warnings and turn calls (by distance *along* the route, like turn-by-turn apps), arrival, off-route, wrong way, and GPS lost. GPS runs at one fix per second during a route and every five seconds otherwise, to save battery.
- **Phrasing.** [`GuidancePhraser`](app/src/main/java/com/example/drishya/navigation/GuidancePhraser.kt) turns events into walker-relative speech: always left, right, ahead and behind, never compass directions.
- **Indoor ↔ outdoor.** [`EnvironmentDetector`](app/src/main/java/com/example/drishya/navigation/EnvironmentDetector.kt) decides whether you are inside. [`JourneyCoordinator`](app/src/main/java/com/example/drishya/navigation/JourneyCoordinator.kt) stitches an indoor leg to the exit onto a street leg. [`NavigationEngine`](app/src/main/java/com/example/drishya/navigation/NavigationEngine.kt) orchestrates both.
- A Google Maps view ([`OutdoorNavScreen`](app/src/main/java/com/example/drishya/ui/outdoor/OutdoorNavScreen.kt)) opens by itself when a street route starts, for a sighted companion. It shows the next instruction and its distance, the time left and arrival time, and buttons for an overview, re-centring and stopping.

<p align="center">
  <img src="docs/screenshots/outdoor-navigation.jpg" alt="Outdoor walking navigation to Nava Nalanda Central Library: 314 m, continue to your destination, 4 min, arrive 10:56 am" width="260">
  <br><sub>Walking to a campus library: 314 m and 4 minutes to go, with the route followed on the map</sub>
</p>

### 6. Building indoor maps

There are two ways to make a map of a new building:

| | How | Where distances come from |
|---|---|---|
| **Walk it** | Say *"start mapping"*, walk, say *"mark kitchen"* at each room, then *"finish mapping"*. [`MapRecorder`](app/src/main/java/com/example/drishya/mapping/MapRecorder.kt) records the path and builds the graph, routing along the corridor rather than through other rooms. | Your own steps and compass heading |
| **Photograph a floor plan** | In the **MAP** tab, pick a photo of the plan. The `ingestFloorPlan` Cloud Function sends it to GPT-4o. [`MapSchemaTranslator`](app/src/main/java/com/example/drishya/mapping/MapSchemaTranslator.kt) converts the reply into a Drishya map, named from the plan's title. | The plan's scale, as read by the model |

[`MapStore`](app/src/main/java/com/example/drishya/mapping/MapStore.kt) keeps a library of maps on the phone, so you can switch between buildings or go back to the demo map.

### 7. Cloud backend

The app uses Firebase Authentication (email or phone OTP) and Cloud Firestore for user profiles and telemetry logs. AI features run in Firebase Cloud Functions ([`functions/index.js`](functions/index.js), Node 22):

| Function | What it does | Model | Daily limit per user |
|---|---|---|---|
| `accountExists` | Sign-up check: "is this email or phone already registered?" Returns booleans only. | — | — |
| `ingestFloorPlan` | Floor-plan photo → indoor map JSON | GPT-4o | 20 |
| `describeScene` | Camera frame → one- or two-sentence description | GPT-4o-mini | 150 |
| `askAssistant` | General spoken question → short spoken answer, with brief history | GPT-4o-mini | 200 |

Each function owns its prompt and model, requires a signed-in user and enforces its daily limit server-side.

## Security and privacy

- **No secrets in the repository.** `local.properties`, `google-services.json`, `.env` files, keystores and service-account files are all gitignored.
- **The OpenAI key never ships in the app.** It lives in Firebase Secret Manager and is used only by the Cloud Functions.
- **The Google Maps key is locked to the app.** It does ship in the APK, because Google's SDKs need it on the device. Every Google REST call carries the app's package name and signing-certificate fingerprint (`X-Android-Package` / `X-Android-Cert`), so the key can be restricted in Google Cloud to this app and to the APIs it uses.
- **Firestore rules are default-deny.** Users can write only their own profile and their own logs. Quota counters are server-only.
- **Face data stays on the phone.** Enrolled faces are stored as embeddings on the device and are never uploaded.
- **Camera images leave the phone only when you ask:** "read this" while online (to Google Cloud Vision), "describe the scene" (to the Cloud Function), and floor-plan uploads. Obstacle detection, object naming, face recognition and offline reading are all on the device.

## Design principles

These came from field testing and are kept on purpose:

- **No silent failure.** With no screen to glance at, silence looks the same as a crash. Every wait for the mic or speech has a time limit, so a stuck state can never leave the app deaf. Slow answers get a short *"still working"*. The app asks to be exempt from battery optimisation, because a frozen app gets no camera, speech or network and reports no error.
- **Say less.** Spoken lists are capped at three items. While navigation is running it owns the voice, and ambient chatter becomes a soft sound. The same person isn't announced twice within seconds, and desk clutter such as laptops and keyboards isn't warned about.
- **Safety first.** A hazard warning can interrupt anything, nothing interrupts a hazard warning, and whatever it cut off is replayed.
- **No accidental triggers.** Tapping anywhere on the screen does not open the mic. That was removed because pocket touches kept triggering it.
- **Pure logic, fast tests.** Routing, intent classification, the announcer, guidance phrasing, map recording and step detection avoid Android dependencies, so they run as plain JVM unit tests in seconds.

## Tech stack

| Area | Technology |
|---|---|
| App | Kotlin 2.3, Jetpack Compose (Material 3), Navigation 3, CameraX, Android foreground service, minSdk 26 / targetSdk 36 |
| On-device ML | TensorFlow Lite 2.17: YOLOv8n (80 COCO classes), MobileFaceNet, openWakeWord. ML Kit: face detection, text recognition (Latin + Devanagari) |
| Voice | openWakeWord ("Hey Jarvis"), Android SpeechRecognizer, Android TextToSpeech (English + Hindi) |
| Navigation | A* on indoor graphs, step-based dead reckoning, Google Routes / Places / Geocoding, OSRM fallback, Google Maps SDK + Maps Compose |
| Cloud | Firebase Auth, Cloud Firestore, Cloud Functions (Node 22), Google Cloud Vision |
| AI | OpenAI GPT-4o (floor plans), GPT-4o-mini (scene descriptions, questions), called only from Cloud Functions |
| Build & test | Gradle (Kotlin DSL), R8, JUnit 4, kotlinx-coroutines-test, Compose UI test |

## Getting started

**You need:** Android Studio (or the Android SDK command-line tools), JDK 17, and a phone running Android 8.0 or later. Use a real phone if you can, because the camera, sensors and wake word don't do much in an emulator.

1. **Clone the repository.**
   ```bash
   git clone https://github.com/mahim83/Drishya-CPG-137.git
   cd Drishya-CPG-137
   ```
2. **Add your keys.** Copy `local.properties.example` to `local.properties` and fill in:
   ```properties
   sdk.dir=/path/to/Android/sdk
   maps.api.key=YOUR_GOOGLE_CLOUD_KEY      # Routes, Places (New), Geocoding, Cloud Vision, Maps SDK for Android enabled
   # vision.api.key=OPTIONAL_SEPARATE_KEY  # only if Cloud Vision uses a different key
   ```
3. **Connect Firebase.** Create a Firebase project, add an Android app with package `com.example.drishya`, enable Email and Phone sign-in, and put the downloaded `google-services.json` in `app/`. [FIREBASE_GUIDE.md](FIREBASE_GUIDE.md) walks through it.
4. **Build and install.**
   ```bash
   ./gradlew :app:assembleDebug          # Windows: gradlew.bat :app:assembleDebug
   ```
   The build makes one APK per CPU type, in `app/build/outputs/apk/debug/`. Most phones need the `arm64-v8a` one.
5. **Optional: deploy the cloud side.** This powers floor-plan reading, scene descriptions and questions.
   ```bash
   firebase functions:secrets:set OPENAI_API_KEY
   firebase deploy --only functions,firestore:rules
   ```

> 🔒 `local.properties`, `google-services.json`, `.env` files and keystores are gitignored. Never commit them.

**First launch:** allow camera, microphone, location and physical-activity access. Then set battery use to **Unrestricted** (Settings → Apps → Drishya → Battery), or Android may freeze the app in the background without warning.

## Project structure

```
.
├── app/
│   ├── src/main/java/com/example/drishya/
│   │   ├── core/         Foreground service (runs everything), shared state, step detection, trace recorder
│   │   ├── wakeword/     On-device "Hey Jarvis" detector (openWakeWord pipeline + AudioRecord listener)
│   │   ├── voice/        Intent classifier, conversation state, speech priority queue, repeat gate
│   │   ├── speech/       Text-to-speech, mic sessions, sound cues
│   │   ├── announce/     World model + the policy that decides what to say
│   │   ├── vision/       Camera, YOLO detector, faces, text reading, scene description, object inventory
│   │   ├── navigation/   Indoor map + A* + router, outdoor routes, route tracking, guidance phrasing, place search
│   │   ├── mapping/      Map recording by walking, floor-plan ingestion, map library
│   │   ├── assistant/    General questions
│   │   ├── data/         Firebase auth, Firestore, telemetry logs
│   │   └── ui/           Compose screens: auth, main, map upload, outdoor map, people, design system
│   ├── src/main/assets/  yolov8n.tflite, mobile_face_net.tflite, wake-word models, demo indoor map
│   ├── src/test/         JVM unit tests
│   └── src/androidTest/  Instrumented UI test
├── functions/            Firebase Cloud Functions (floor plans, scene, assistant, sign-up check)
├── docs/screenshots/     Screenshots used in this README
├── firestore.rules       Firestore security rules
├── USER_GUIDE.md         Every voice command, for users and helpers
├── TESTING.md            Step-by-step phone test script
└── FIREBASE_GUIDE.md     Firebase setup walkthrough
```

## Testing

```bash
./gradlew :app:testDebugUnitTest                  # 37 JVM test classes, ~6,000 lines
./gradlew :app:testDebugUnitTest --tests "com.example.drishya.navigation.IndoorRouterTest"   # one class
./gradlew :app:connectedDebugAndroidTest          # instrumented UI test (needs a device)
```

The unit tests cover:
- Intent classification, including real misheard phrases from field logs, and multi-turn conversations.
- The announcer policy and world model, with an injectable clock.
- Indoor maps, A* routing, the indoor router, and navigation on recorded maps.
- Outdoor route parsing, route geometry, route tracking, guidance phrasing and spoken addresses.
- Map recording, floor-plan translation and map naming.
- The speech priority queue, the wake-word pipeline, OCR layout and text clean-up, face matching, and step detection.

For testing on a real phone, **[TESTING.md](TESTING.md)** is a round-by-round voice-command script with the expected reply for each step.

## Results

**Floor-plan reading.** Seven test floor plans with known answer keys (a home, hostel, college, apartment, hospital, office and a bilingual Hindi/English school) were uploaded and scored:

| | Result |
|---|---|
| Room names read | 61 / 62 |
| Rooms placed the right way forward or back | 54 / 54 |
| Rooms on the correct side (left/right) | 45 / 49 |
| Walking-distance error | about ±1.8 m |

**Wake word.** Moving from the system speech recogniser to the on-device openWakeWord detector solved the main field failure: the recogniser had returned "no match" for the bare name in most attempts.

## Status and limitations

Drishya is a working prototype. Its developers have tested it on their own phones, but not yet with blind users at scale. Known gaps:

- **Step counting** sometimes counts hand movement as steps, which inflates distances on maps recorded by walking. Fixing it properly needs recordings of real walks with known step counts. The tooling exists (`TraceRecorder` and `TraceReplayerTest`), but no such recordings have been collected yet.
- **Floor-plan reading** is good but not perfect. A few rooms still land on the wrong side on L-shaped corridors, so check a new map by walking its main route once.
- **Outdoor guidance** depends on GPS, which can drift by tens of metres between tall buildings.
- **Release builds** are minified with R8 but not yet signed.
- **The wake word is fixed** to "Hey Jarvis", and its model is licensed for non-commercial use only (see [Licence](#licence)).

## Further documentation

| Document | For |
|---|---|
| [USER_GUIDE.md](USER_GUIDE.md) | Every voice command: what to say, what Drishya does, what to do next |
| [TESTING.md](TESTING.md) | A round-by-round test script for a real phone |
| [FIREBASE_GUIDE.md](FIREBASE_GUIDE.md) | Setting up the Firebase project |

## Team

Capstone project **CPG-137**:

| Name | Roll number |
|---|---|
| Saniya Arora | 102303952 |
| Eshika | 102303954 |
| Mahim Katiyar | 102303958 |
| Swapnil Rao | 102303959 |
| Kanika | 102313062 |

## Licence

The "Hey Jarvis" wake-word model is from [openWakeWord](https://github.com/dscripka/openWakeWord) and is licensed **CC BY-NC-SA 4.0** (non-commercial). See [`app/src/main/assets/wakeword/NOTICE.txt`](app/src/main/assets/wakeword/NOTICE.txt). Any commercial use of Drishya would need a different wake-word model.

YOLOv8 is by Ultralytics, MobileFaceNet by Chen et al., and ML Kit and Cloud Vision are Google services, each under its own terms.
