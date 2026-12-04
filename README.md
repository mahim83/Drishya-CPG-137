# Drishya

Drishya ("vision" in Hindi) is an Android app that helps blind and low-vision people get around on their own. It runs hands-free with the phone in a pocket: say **"Hey Jarvis"**, then a command, and Drishya answers out loud. It warns about obstacles, recognises people you know, reads signs, and gives spoken turn-by-turn directions indoors and outdoors.

## What it does

| Say | Drishya |
|---|---|
| "Take me to the washroom" | Guides you there on the indoor map, step by step |
| "Take me to the nearest pharmacy" | Finds it and walks you there by street, turn by turn |
| "Read this" | Reads the sign or label the camera is pointed at (English and Hindi) |
| "What's in front of me?" | Names the objects the camera sees, on the phone |
| "Describe the scene" | Describes the whole view in a sentence or two |
| "Where am I?" | Tells you where you are on the route or in the building |
| A general question ("what is diabetes?") | Answers it briefly |

While you walk, it speaks up on its own only when it matters: an obstacle in your path, or a known person nearby. Everything works with the screen off.

You can also build an indoor map in two ways: **walk it** and say "mark kitchen" at each place, or **photograph a floor plan** and let the app read it.

The full list of commands is in [USER_GUIDE.md](USER_GUIDE.md). A step-by-step script for testing on a phone is in [TESTING.md](TESTING.md).

## How it works

- **Wake word:** an on-device [openWakeWord](https://github.com/dscripka/openWakeWord) model listens for "Hey Jarvis" without the internet. The speech recogniser opens only after it fires.
- **Vision:** YOLOv8n (TensorFlow Lite, 80 COCO classes) for obstacles and objects, with distance estimated from box height. ML Kit and MobileFaceNet handle face recognition. Text is read by Google Cloud Vision when online and by ML Kit on the phone when offline.
- **Indoor navigation:** each map is a graph of rooms and corridor junctions in metres. A* finds the route, and step counting tracks where you are along it.
- **Outdoor navigation:** Google Routes, with OSRM as a fallback. Your GPS position is matched to the route, and guidance is spoken in left/right terms, never compass directions.
- **One voice:** detectors never speak directly. They report to a shared world model, and a single policy decides what, if anything, is worth saying. Its default answer is to stay quiet.
- **Backend:** Firebase Auth and Firestore, plus Cloud Functions that call OpenAI for floor-plan reading, scene descriptions and general questions. The OpenAI key stays on the server, and each user has a daily limit.

## Project layout

```
app/                 Android app (Kotlin, Jetpack Compose)
  src/main/java/com/example/drishya/
    core/            the foreground service that runs everything, step detection
    voice/ speech/   wake word sessions, intent classifier, text-to-speech
    wakeword/        on-device "Hey Jarvis" detector
    announce/        world model and the policy that decides what to say
    vision/          camera, object detection, faces, text reading, scene description
    navigation/      indoor and outdoor routing and guidance
    mapping/         building indoor maps (by walking or from a floor plan)
    ui/              Compose screens
  src/test/          JVM unit tests
functions/           Firebase Cloud Functions (Node 22)
website/             floor-plan viewer (Firebase Hosting)
firestore.rules      Firestore security rules
```

## Building

You need Android Studio (or the Android SDK), JDK 17, and an Android 8.0+ phone (API 26). Development targets API 36.

1. Copy `local.properties.example` to `local.properties` and fill in `sdk.dir` and `maps.api.key`, a Google Cloud key with Routes, Places, Geocoding and Cloud Vision enabled. You can optionally set `vision.api.key` to use a separate key for Cloud Vision.
2. Put your Firebase project's `google-services.json` in `app/` (package `com.example.drishya`).
3. Build and test:

```
./gradlew :app:assembleDebug          # debug APKs, one per ABI
./gradlew :app:testDebugUnitTest      # unit tests
```

For the Cloud Functions, store the OpenAI key once, then deploy:

```
firebase functions:secrets:set OPENAI_API_KEY
firebase deploy --only functions,firestore:rules,hosting
```

`local.properties`, `google-services.json` and any keys are gitignored. Never commit them.

## Known limitations

- The step counter counts some hand movement as steps, which inflates distances on maps recorded by walking.
- Floor-plan reading is good but not perfect. On the seven test plans, 45 of 49 rooms land on the correct side.
- Release builds are not signed yet.

## Licence note

The "Hey Jarvis" wake-word model is openWakeWord's pre-trained model, licensed CC BY-NC-SA 4.0 (non-commercial). See `app/src/main/assets/wakeword/NOTICE.txt`. Using Drishya commercially would require a different wake-word model.
