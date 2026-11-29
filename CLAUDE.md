# Drishya

Drishya ("vision" in Hindi) is an Android assistive-navigation app for blind and low-vision users. It runs hands-free with the phone in a pocket: a wake word ("Hey Jarvis"), a camera pipeline that spots obstacles, faces and text, and spoken turn-by-turn navigation both indoors and outdoors. There is no screen to fall back on, so **silent failure is the worst failure** — see "Design principles".

Package `com.example.drishya` · Kotlin 2.3 · Jetpack Compose · minSdk 26 / target+compile 36 · single `:app` module · JDK 17.

## Layout

This directory (`Drishya/AntigravityProjects`) is the Gradle project and the git repo root.

| Path | What it is |
|---|---|
| `app/` | The Android app (all code below) |
| `functions/index.js` | Firebase Cloud Functions (Node 22, v2 `onCall`): `accountExists` — signup "email/phone taken?" check; `ingestFloorPlan` — floor-plan photo → OpenAI vision → map JSON (holds the OpenAI key server-side) |
| `website/floor-plan.html` | Static floor-plan viewer, deployed via Firebase Hosting (`/` rewrites to it) |
| `firestore.rules` | Firestore security rules (default-deny; see Security) |
| `FIREBASE_GUIDE.md` | Firebase onboarding for a web developer — setup walkthrough, not architecture |
| `*.py` at root | One-off helper scripts (icon generation, image checks) — not part of the build |

Outside this directory, in the parent folders: `../best.tflite` + `../dataset.yaml` (custom 14-class YOLO model and its Kaggle training config) and `../test_floorplans/` (sample floor-plan images for map ingestion). These are **not** in the git repo.

## Commands

Run from this directory. On Windows use `gradlew.bat` (or `./gradlew` in Git Bash).

```
./gradlew :app:assembleDebug                 # build debug APK (ABI-split: one APK per ABI, no universal APK)
./gradlew compileDebugKotlin --console=plain # fast compile check
./gradlew :app:testDebugUnitTest             # JVM unit tests (~4,300 lines under app/src/test)
./gradlew :app:testDebugUnitTest --tests "com.example.drishya.navigation.IndoorRouterTest"   # one class
./gradlew :app:connectedDebugAndroidTest     # instrumented test (needs a device) — only MainScreenTest
./gradlew :app:assembleRelease               # R8-minified release APKs (unsigned — no signingConfig yet)
firebase functions:secrets:set OPENAI_API_KEY # one-time: store the OpenAI key for ingestFloorPlan
firebase deploy --only functions             # deploy the Cloud Functions (from this directory)
firebase deploy --only firestore:rules       # deploy security rules
firebase deploy --only hosting               # deploy website/
```

The first two `gradlew` commands are pre-approved in `.claude/settings.local.json`.

**Release builds** minify with R8 using `app/proguard-rules.pro` (keep rules for TFLite JNI, ML Kit, kotlinx.serialization nav keys). R8 breakage in reflection/JNI code compiles fine and fails at runtime, so after changing those rules, install a release APK and exercise obstacle detection, face recognition and OCR on a device. The release APKs are unsigned until a `signingConfig` is added.

## Setup / secrets

1. Copy `local.properties.example` → `local.properties` (gitignored) and fill in `sdk.dir`, `maps.api.key`. The OpenAI key is **not** a local property: it lives in Secret Manager (`firebase functions:secrets:set OPENAI_API_KEY`) and is used only by the `ingestFloorPlan` function.
2. `app/google-services.json` is gitignored; get it from the Firebase console (package `com.example.drishya`).
3. The Maps key is injected as `BuildConfig.MAPS_API_KEY` and a `${mapsApiKey}` manifest placeholder. **Never hardcode keys in source, and never add the OpenAI key back to BuildConfig.** Leftover `gemini.api.key` / `groq.api.key` / `openai.api.key` lines in an old `local.properties` are ignored by the build.
4. Never print or paste `local.properties` contents.

## Architecture

**The foreground service is the app.** `core/NavigationForegroundService.kt` (~2,100 lines) owns the microphone, speech, location, vision pipeline, step detection and navigation, so everything keeps working screen-off. `MainActivity` is a thin shell: it handles permissions, shows the Compose UI, and — while visible — owns the camera, forwarding detections to the service via callbacks on `DrishyaState`. Don't duplicate navigation/step logic into the activity.

| Package | Responsibility |
|---|---|
| `core/` | `NavigationForegroundService`, `DrishyaState` (shared singleton state/callbacks), step detection (`StepDetectionCore` is pure Kotlin, `StepDetector` wraps the sensor), `TraceRecorder`, `GoogleApiHeaders` (app identity headers for Google REST calls, initialised in `DrishyaApp`) |
| `voice/`, `speech/` | Wake word + mic sessions (`VoiceIntentManager`), TTS (`SpeakerManager`), `IntentClassifier`, `ConversationState` (one state machine for dialog context), `SpeechQueue` priority lanes, `RepeatGate` |
| `announce/` | `WorldModel` + `AnnouncerPolicy` — the single gate for *proactive* speech (see below) |
| `vision/` | `VisionManager` (CameraX), `YoloObjectDetector` (TFLite YOLOv8), `FaceRecognizer`/`FaceMatcher`/`FaceStore` (ML Kit detection + MobileFaceNet embeddings), on-device ML Kit OCR + `CloudVisionOcr` (Google Cloud Vision, for "read this"), `SpokenText`/`OcrLayout` |
| `navigation/` | Indoor: `IndoorMap` (graph from `indoor_map.json`), `PathFinder` (A*), `IndoorRouter` (dead-reckoning position + guidance). Outdoor: `OutdoorRouteProvider` (Google Routes API, OSRM fallback; network only) → `GoogleRouteParser`/`OsrmRouteParser` → `WalkingRoute`; `RouteTracker` (pure: snaps each GPS fix onto the route via `RouteGeometry`, emits `GuidanceEvent`s — turn warnings/calls by distance *along* the route, arrival, off-route, wrong way, GPS lost); `GuidancePhraser` (pure: events → walker-relative speech, never compass words); `PlaceSearchProvider` (Places/Geocoding), `OutdoorHeading`/`CompassSensor`. GPS runs at 1 fix/s while a street route is active (`LocationProvider.setNavigationMode`), 5 s otherwise. `EnvironmentDetector` decides indoor vs outdoor; `JourneyCoordinator` stitches indoor→outdoor legs; `NavigationEngine` is the guidance orchestrator — it owns an `IndoorRouter` and `OutdoorRouteProvider` and speaks milestones/turn instructions through `SpeakerManager` |
| `mapping/` | Building an indoor map: `MapRecorder` (record-by-walking), `MapIngestionClient` (floor-plan image → `ingestFloorPlan` Cloud Function → JSON; needs a signed-in Firebase user), `MapSchemaTranslator`, `MapStore` |
| `data/` | `FirebaseManager` (Auth + Firestore + telemetry logs; falls back to mock/offline), `DataRepository` |
| `ui/` | Compose screens: `auth`, `main`, `map` (upload), `outdoor`, `people`, `design` |

### The announcer pipeline

Detectors **never speak directly**. They write facts into `WorldModel`; `AnnouncerPolicy` is ticked ~1×/s and returns *at most one* utterance (usually none). Priority: EMERGENCY hazard → named face → ambient scene → unknown approaching person. If you add a new detector, feed the world model and let the policy decide; do not call the speaker from the detector. An `interrupts` utterance only cuts off speech of equal or lower priority (`SpeechQueue.mayInterrupt`) — nothing cuts off a SAFETY warning. `AnnouncerPolicy` takes an injectable clock and is fully JVM-testable.

### Indoor map

Maps are graphs: nodes with `x`/`y` in **meters relative to the entry point** (+Y forward, +X right), plus edges. `hidden: true` nodes are corridor junctions — walkable but not valid destinations. The bundled `assets/indoor_map.json` is the default; a user map written to `filesDir/indoor_map.json` takes precedence. The router builds its map in the service's `onCreate`, so **installing a new map requires restarting the service** (`MainActivity.restartNavigationService`).

### Object detection model

Ships the stock COCO `yolov8n.tflite` (80 classes, 640 px) with `coco_labels.txt`. `YoloObjectDetector` reads tensor metadata to self-configure rather than assuming an export layout. The custom 14-class `best.tflite` was tried and **deliberately removed** (it dropped bed/toilet/fridge/tv/dog/bench/plant, has dead `giraffe`/`hot dog` classes, and ran at half the resolution). Don't re-add it without addressing those regressions. Hazard classes and their real-world heights (for pinhole distance) live in the map inside `YoloObjectDetector`.

## Design principles (earned the hard way — keep them)

- **No silent failure.** A frozen process gets no camera, speech or network and reports no error; that is why the manifest requests battery-optimization exemption. Mic/TTS waits are bounded (`CAPTURE_TIMEOUT_MS`, `TTS_WAIT_CAP_MS`) so a stuck flag can never leave the app permanently deaf. Preserve those watchdogs.
- **Say less.** The default correct answer from the announcer is "nothing". Spoken lists are capped (3 results); navigation owns the voice while active (ambient scene becomes a soft earcon).
- **Screen taps don't trigger voice** (removed deliberately — accidental touches kept opening the mic). Voice triggers are the wake word ("Hey Jarvis"), headset button, or volume-down long-press. A SAFETY interruption replays the answer/reading/guidance it cut off (`SpeechQueue.resumeAfterInterruption`).
- **Pure logic stays pure.** `StepDetectionCore`, `AnnouncerPolicy`, `IntentClassifier`, routing and map code avoid Android imports where possible so they run as fast JVM tests. Keep new logic testable the same way.
- **Prefer lazy init on the cold-start path** (e.g. `SpeakerManager` in `MainActivity` is `lazy`).

## Known issue: step detector over-counts hand movement

`StepDetectionCore` counts slight hand movement as steps, inflating dead-reckoned distance in record-by-walking maps. Unresolved. The current constants (EMA 0.25, amplitude gate 0.8, cadence window 400–2000 ms, two-candidate confirmation) were tuned in the field and are the baseline after a failed fix was reverted.

- **Do not tune against generated signals.** A cadence-regularity check scored 100% on synthetic sine traces (perfectly periodic) but in the field reset constantly and dropped many genuine steps. Amplitude alone can't separate the cases either: a hand waved at 0.8 Hz (~2.25) beats a slow walk (~1.51).
- **Do:** record real walks with a known step count via `TraceRecorder` (JSONL in `filesDir/traces/`, pull with `adb shell run-as com.example.drishya ls files/traces`), replay them through `TraceReplayerTest`, and validate against that corpus before changing any constant. `TraceReplayerTest` currently only has a synthetic trace — a real corpus doesn't exist yet.

## Known issue: the system recogniser can't reliably hear "Drishya"

The wake word runs on Android's `SpeechRecognizer` (re-armed every few seconds). Field logs (OnePlus CPH2467, Android 15, en-IN, Nov 2026) show the bare name — about one second of speech, mic open and speech detected — returned as `ERROR_NO_MATCH` in most attempts; longer sentences transcribe fine, and "hey Drishya, who is the…" lost its first words. `EXTRA_BIASING_STRINGS` with the name made it worse (0 of 10+) and was reverted. The recogniser also fails with network errors on flaky Wi-Fi. Fixed by a dedicated on-device detector: `wakeword/WakeWordPipeline` (pure, tested) + `WakeWordListener` (AudioRecord + TFLite) run openWakeWord's models from `assets/wakeword/`. **The wake word is "Hey Jarvis"** (the product owner's choice; openWakeWord's pre-trained model, CC BY-NC-SA 4.0 — non-commercial, see `assets/wakeword/NOTICE.txt`). The classifier's recogniser paths (command sessions, map recording, fallback loop) match "Jarvis" too; "Drishya" no longer wakes anything. Idle listening uses no recogniser at all; the recogniser opens only after the engine fires. The `WAKE:` lines in `VoiceLog` (mic opening/ready/speech/close timings) are the evidence trail.

## Security

- `firestore.rules`: default-deny. `/users/{id}` is readable by any *signed-in* user (phone login must look a profile up by phone number) and writable only by its owner; `/telemetry_logs` is per-user. Tightening `/users` reads fully means moving the phone lookup into a Cloud Function that verifies the caller's phone claim.
- The "is this email/phone registered?" check runs in `accountExists` (admin credentials, returns booleans only) so `/users` doesn't have to be world-readable. It is an enumeration oracle by nature; add App Check or rate limiting if abused.
- The OpenAI key never ships in the APK: `ingestFloorPlan` holds it in Secret Manager, owns the prompt and model (so it can't be used as a general OpenAI proxy), requires Firebase auth, and caps each user at 20 calls/UTC day via `ingest_quota/{uid}` (server-only; default-deny in rules).
- The Maps key does ship in the APK (Routes, Places, Geocoding, Cloud Vision are called from the phone). Every REST call sends `X-Android-Package` / `X-Android-Cert` via `GoogleApiHeaders.apply(connection)`, so the key can be restricted in Google Cloud to *Android apps → `com.example.drishya` + SHA-1* (add both the debug and release SHA-1 from `./gradlew signingReport`) and *API restrictions → Routes, Places (New), Geocoding, Cloud Vision, Maps SDK for Android*. Any new Google REST call must call `GoogleApiHeaders.apply` too, or it will fail once the key is restricted. Geocoding (legacy web service) is the API least guaranteed to honour Android restrictions — if it starts returning `REQUEST_DENIED` after restricting, that is why.
- Secrets that must stay out of git: `local.properties`, `google-services.json`, keystores, service-account JSON, `.env*` (all already in `.gitignore`). `*.zip` is ignored too, so `Drishya_Source_Code.zip` / `project_source.zip` here are stale local backups, not a source of truth.

## Conventions

- Kotlin, 2-space indent in Gradle files, 4-space in Kotlin sources. Long explanatory KDoc comments recording *why* a constant has its value are the house style — keep them accurate when you change the value.
- Tests live beside their package under `app/src/test/java/com/example/drishya/...` with a `*Test.kt` suffix. `unitTests.isReturnDefaultValues = true` stubs `android.util.Log`; `org.json:json` is on the test classpath so map JSON can be built in JVM tests. `navigation/TestMap.kt` provides a shared fixture map.
- `Placeholder.kt` in `core/`, `navigation/`, `speech/` and `vision/` each hold a tiny unused stub class (e.g. `CorePlaceholder`) left from project scaffolding; nothing depends on them.
- Commit messages are imperative, behavior-focused sentences ("Go to the nearest match instead of reading out a list").
