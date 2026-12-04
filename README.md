<p align="center">
  <img src="app/src/main/res/drawable/drishya_logo.jpg" alt="Drishya — context-aware assistive navigation" width="360">
</p>

<h1 align="center">Drishya</h1>

<p align="center">
  <b>A hands-free navigation assistant for blind and low-vision people.</b><br>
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

Drishya ("vision" in Hindi) is an Android app built for someone who can't look at a screen. It runs with the phone in a pocket or on a lanyard and talks to its user. The camera spots obstacles, faces and signs, and the app gives spoken turn-by-turn directions, both inside buildings and on the street.

It was built as capstone project **CPG-137**.

<p align="center">
  <img src="docs/screenshots/navigation.jpg" alt="Indoor navigation: Turn left, 3 meters to Washroom, with a person detected 4.1 m ahead" width="200">
  &nbsp;
  <img src="docs/screenshots/maps.jpg" alt="Map tab: build a map from a floor-plan photo or by walking" width="200">
  &nbsp;
  <img src="docs/screenshots/record-map.jpg" alt="Recording a map by walking: Entrance, kitchen, bedroom" width="200">
  &nbsp;
  <img src="docs/screenshots/sign-in.jpg" alt="Sign-in screen" width="200">
</p>
<p align="center"><sub>Indoor guidance with live obstacle detection · building maps · recording a map by walking · sign-in</sub></p>

## Contents

- [What it does](#what-it-does)
- [Talking to Drishya](#talking-to-drishya)
- [How it works](#how-it-works)
- [Design principles](#design-principles)
- [Tech stack](#tech-stack)
- [Getting started](#getting-started)
- [Project structure](#project-structure)
- [Testing](#testing)
- [Status and limitations](#status-and-limitations)
- [Licence](#licence)

## What it does

| | |
|---|---|
| 🎙️ **Hands-free** | An on-device wake word ("Hey Jarvis") opens the mic. No internet is needed to listen, and everything works with the screen off. A headset button or the on-screen mic also works. |
| 🚧 **Obstacle warnings** | A YOLOv8 model on the phone spots people, chairs, vehicles, bikes, benches, stop signs and other hazards and says how far away they are: *"Chair, 2 meters ahead."* |
| 🧭 **Indoor navigation** | Routes through a building's map and guides by counting steps: *"Walk 5 meters forward… Turn left. 3 meters to Washroom."* |
| 🗺️ **Outdoor navigation** | Finds a place by name or type (*"take me to the nearest pharmacy"*) and walks you there by street, with turns called by distance along the route. |
| 📖 **Reads text** | *"Read this"* reads signs and labels in **English and Hindi**: Google Cloud Vision when online, on-device ML Kit when offline. |
| 👀 **Describes the view** | *"What's in front of me?"* names the objects the phone sees. *"Describe the scene"* gives a one-or-two-sentence description from an AI model. |
| 🙋 **Recognises people** | Enrolled family and friends are announced by name as they approach. Face data never leaves the phone. |
| 🏗️ **Builds indoor maps** | Two ways: **walk the building** and say *"mark kitchen"* at each room, or **photograph a floor plan** and let the AI read it. |
| 💬 **Answers questions** | General questions (*"what is diabetes?"*) get short spoken answers. |

## Talking to Drishya

Say **"Hey Jarvis"**, wait for the beep, then speak:

| You say | Drishya |
|---|---|
| "Take me to the washroom" | Plans a route on the indoor map and starts guiding |
| "Navigate to Connaught Place" | Searches the place and starts street directions |
| "How far?" · "What's next?" · "Repeat" | Remaining distance, the next instruction, or the last thing it said |
| "Read this" | Reads the text in front of the camera |
| "What's in front of me?" | Lists the objects the camera sees, without a network call |
| "Describe the scene" | Describes the view in a sentence or two |
| "Where am I?" | Your position on the route or in the building |
| "Stop object alerts" · "Start object alerts" | Turns spoken obstacle warnings off or on |
| "Start mapping" … "Mark kitchen" … "Finish mapping" | Builds an indoor map as you walk |

Every command, with the replies to expect, is in the **[User Guide](USER_GUIDE.md)**.

## How it works

```mermaid
flowchart LR
    subgraph Inputs
        WW["Wake word<br/>(openWakeWord, on-device)"]
        MIC["Speech recogniser"]
        CAM["Camera"]
        SENS["Step counter · compass · GPS"]
    end

    subgraph Phone["On the phone"]
        IC["Intent classifier"]
        YOLO["YOLOv8n<br/>obstacles & objects"]
        FACE["Face recognition<br/>ML Kit + MobileFaceNet"]
        OCR["Text reading<br/>Cloud Vision → ML Kit fallback"]
        WM["World model"]
        AP["Announcer policy<br/>decides what's worth saying"]
        NAV["Navigation engine<br/>indoor A* · outdoor route tracking"]
        TTS["Speech queue → TTS<br/>English & Hindi"]
    end

    subgraph Cloud["Cloud (Firebase Functions)"]
        FP["ingestFloorPlan<br/>floor plan → map"]
        SC["describeScene"]
        AS["askAssistant"]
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
    WM --> AP --> TTS
    NAV --> TTS
    OCR --> TTS
    SC --> TTS
    AS --> TTS
```

**A foreground service is the real app.** It owns the mic, camera pipeline, sensors, speech and navigation, so everything keeps running with the screen off. The visible screens are a thin shell over it.

**One voice, one gate.** Detectors never speak directly. They report what they see to a shared *world model*, and five times a second an *announcer policy* picks at most one thing to say. The order of priority is a hazard in your path, then a known face, then the scene. Most of the time the right answer is to stay quiet.

**Indoor maps are graphs** of rooms and corridor junctions measured in metres from the entrance. A* finds the route, and step counting tracks how far along it you are. A map can come from:
- **Walking it.** Distances come from your own steps.
- **A floor-plan photo.** A Cloud Function sends it to GPT-4o and converts the reply into a map. On seven test plans with known answers, it put **54 of 54** rooms the right way forward or back and **45 of 49** on the correct side, with about ±1.8 m of distance error.

**Outdoor routes** come from the Google Routes API, with OSRM as a fallback. Each GPS fix is matched to the route, and turns are announced by distance *along* the route, always as left and right, never compass directions.

**Keys stay off the phone where it matters.** The OpenAI key lives only in Firebase Secret Manager. Each Cloud Function owns its prompt, requires sign-in and has a per-user daily limit. Google API calls from the app carry the app's package signature, so the key can be locked to this app.

## Design principles

These came from field testing and are kept on purpose:

- **No silent failure.** With no screen to glance at, silence looks the same as a crash. Every wait for the mic or speech is time-limited, and slow answers get a short *"still working"* so the user is never left guessing.
- **Say less.** Spoken lists are capped at three items. While navigation is running, it owns the voice, and ambient chatter becomes a soft sound.
- **Safety first.** A hazard warning can interrupt anything, and nothing interrupts a hazard warning. Whatever it cut off is replayed afterwards.
- **Pure logic, fast tests.** Routing, intent classification, the announcer and step detection avoid Android dependencies so they run as plain JVM unit tests.

## Tech stack

| Area | Technology |
|---|---|
| App | Kotlin 2.3, Jetpack Compose, CameraX, Android foreground service |
| Vision | TensorFlow Lite (YOLOv8n, 80 COCO classes), ML Kit face detection + MobileFaceNet, ML Kit text recognition (Latin + Devanagari), Google Cloud Vision |
| Voice | openWakeWord ("Hey Jarvis"), Android SpeechRecognizer, Android TextToSpeech |
| Navigation | A* on indoor graphs, step-based positioning, Google Routes / Places / Geocoding, OSRM fallback, Google Maps SDK |
| Backend | Firebase Auth, Cloud Firestore, Cloud Functions (Node 22), Firebase Hosting |
| AI | OpenAI GPT-4o (floor plans), GPT-4o-mini (scene descriptions, questions), called only from Cloud Functions |

## Getting started

**You need:** Android Studio (or the Android SDK command-line tools), JDK 17, and a phone running Android 8.0 or later. A real phone is strongly recommended, because the camera, sensors and wake word don't do much in an emulator.

1. **Clone the repository.**
   ```bash
   git clone https://github.com/mahim83/Drishya-CPG-137.git
   cd Drishya-CPG-137
   ```
2. **Add your keys.** Copy `local.properties.example` to `local.properties` and fill in:
   ```properties
   sdk.dir=/path/to/Android/sdk
   maps.api.key=YOUR_GOOGLE_CLOUD_KEY      # Routes, Places, Geocoding, Cloud Vision, Maps SDK enabled
   # vision.api.key=OPTIONAL_SEPARATE_KEY  # only if Cloud Vision uses a different key
   ```
3. **Connect Firebase.** Create a Firebase project, add an Android app with package `com.example.drishya`, and put its `google-services.json` in `app/`.
4. **Build and install.**
   ```bash
   ./gradlew :app:assembleDebug
   ```
   The build makes one APK per CPU type, in `app/build/outputs/apk/debug/`.
5. **Optional: deploy the Cloud Functions.** These power floor-plan reading, scene descriptions and questions.
   ```bash
   firebase functions:secrets:set OPENAI_API_KEY
   firebase deploy --only functions,firestore:rules,hosting
   ```

> 🔒 `local.properties`, `google-services.json`, `.env` files and keystores are gitignored. Never commit them. No API keys are stored in this repository.

On first launch, allow the camera, microphone, location and activity permissions. Also set battery use to **Unrestricted**, or Android may freeze the app in the background without warning.

## Project structure

```
app/src/main/java/com/example/drishya/
├── core/         Foreground service (runs everything), shared state, step detection
├── wakeword/     On-device "Hey Jarvis" detector
├── voice/        Intent classifier, conversation state, speech priority queue
├── speech/       Text-to-speech, voice sessions, sound cues
├── announce/     World model + the policy that decides what to say
├── vision/       Camera, object detection, faces, text reading, scene description
├── navigation/   Indoor routing (A*), outdoor route tracking, guidance phrasing
├── mapping/      Building maps by walking or from a floor plan
├── assistant/    General questions
├── data/         Firebase auth, Firestore, logs
└── ui/           Compose screens
functions/        Firebase Cloud Functions (floor plans, scene, assistant, signup check)
website/          Floor-plan viewer (Firebase Hosting)
docs/             Screenshots
```

## Testing

```bash
./gradlew :app:testDebugUnitTest                  # 35 JVM test classes
./gradlew :app:connectedDebugAndroidTest          # instrumented UI test (needs a device)
```

The unit tests cover:
- Intent classification, including real misheard phrases from field logs.
- The announcer policy and indoor routing.
- Outdoor route tracking, map recording and floor-plan translation.
- Text clean-up and the wake-word pipeline.

For testing on a real phone, **[TESTING.md](TESTING.md)** is a round-by-round voice-command script with the expected reply for each step.

## Status and limitations

Drishya is a working prototype, tested by its developers on their own phones, not yet with blind users at scale. Known gaps:

- **Step counting** sometimes counts hand movement as steps, which inflates distances on maps recorded by walking. Fixing it needs recordings of real walks, which haven't been collected yet.
- **Floor-plan reading** is good but not perfect. A few rooms still land on the wrong side on L-shaped corridors, so check a new map by walking its main route once.
- **Outdoor guidance** depends on GPS, which can drift by tens of metres between tall buildings.
- **Release builds** are not signed yet.

## Licence

The "Hey Jarvis" wake-word model is from [openWakeWord](https://github.com/dscripka/openWakeWord) and is licensed **CC BY-NC-SA 4.0** (non-commercial). See [`app/src/main/assets/wakeword/NOTICE.txt`](app/src/main/assets/wakeword/NOTICE.txt). Any commercial use of Drishya would need a different wake-word model.
