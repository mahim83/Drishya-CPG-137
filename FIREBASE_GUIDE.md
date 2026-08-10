# Firebase Setup Guide for Android (Web Developer Handoff)

This guide helps you set up Firebase (Authentication and Cloud Firestore Database) for the **Drishya** Android application. If you have only worked with Firebase for Web, this document details the differences and exact steps required to transition to Android.

---

## Step 1: Create a Project in Firebase Console
1. Go to the [Firebase Console](https://console.firebase.google.com/).
2. Click **Add Project** (or select an existing one).
3. Name your project (e.g., `Drishya-Assistive-Navigation`) and click **Continue**.
4. Choose whether to enable Google Analytics (optional) and click **Create Project**.

---

## Step 2: Add an Android App to your Firebase Project
1. In the Project Overview page of the Firebase Console, click the **Android** icon (or click **Add app** > **Android**).
2. Enter the **Android Package Name**:
   * Must match exactly: **`com.example.drishya`** (defined in your `AndroidManifest.xml` and `app/build.gradle.kts`).
3. Enter an App Nickname (optional, e.g., `Drishya Android HUD`).
4. **Debug signing certificate SHA-1** (optional, but highly recommended for Authentication features like Google Sign-In or phone number validation):
   * Open a terminal in Android Studio.
   * Run the command: `./gradlew signingReport` (on Windows use `gradlew.bat signingReport`).
   * Find the `SHA1` fingerprint under the `debug` variant configuration and paste it here.
5. Click **Register app**.

---

## Step 3: Download and Place the Configuration File
1. Download the **`google-services.json`** configuration file.
2. Open Android Studio, switch the Project view to **Project** (instead of the default *Android* view dropdown at the top-left).
3. Move/Paste `google-services.json` directly into the **`app` directory** of your project:
   ```text
   Drishya/
   └── AntigravityProjects/
       ├── build.gradle.kts
       ├── settings.gradle.kts
       └── app/
           ├── build.gradle.kts
           ├── google-services.json  <-- Place here!
           └── src/
   ```
4. Return to the Firebase Console and click **Next**.

---

## Step 4: Configure Gradle to use Google Services
To parse the `google-services.json` file and inject the credentials, add the Google Services plugin to your Gradle configuration.

### A. Update the Top-Level `build.gradle.kts`
Open `AntigravityProjects/build.gradle.kts` and register the plugin:
```kotlin
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    
    // Add this line (version catalog reference)
    id("com.google.gms.google-services") version "4.4.1" apply false
}
```

### B. Update the App-Level `app/build.gradle.kts`
Open `AntigravityProjects/app/build.gradle.kts` and apply the plugin at the top:
```kotlin
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    
    // Add this line at the bottom of the plugins block
    id("com.google.gms.google-services")
}
```

---

## Step 5: Add Firebase dependencies to Version Catalog & Build Configuration

Instead of direct web script imports (`import { initializeApp } from "firebase/app"`), Android uses **Gradle dependencies** managed via the **Version Catalog** (`libs.versions.toml`).

### A. Register Firebase in `gradle/libs.versions.toml`
Open `gradle/libs.versions.toml` and add these entries under `[versions]`, `[libraries]`:

```toml
[versions]
# ... other versions ...
firebaseBom = "33.1.1" # Manages versions for all Firebase dependencies automatically

[libraries]
# ... other libraries ...
firebase-bom = { group = "com.google.firebase", name = "firebase-bom", version.ref = "firebaseBom" }
firebase-auth = { group = "com.google.firebase", name = "firebase-auth-ktx" }
firebase-firestore = { group = "com.google.firebase", name = "firebase-firestore-ktx" }
```

### B. Add Dependencies in `app/build.gradle.kts`
Open `app/build.gradle.kts` and add these references in your `dependencies { ... }` block:

```kotlin
dependencies {
    // ... existing dependencies ...

    // Import the Firebase BoM
    implementation(platform(libs.firebase.bom))

    // Add Firebase Authentication and Cloud Firestore libraries
    implementation(libs.firebase.auth)
    implementation(libs.firebase.firestore)
}
```

Click **Sync Now** in the top bar of Android Studio to download the SDKs.

---

## Step 6: Enable Services in Firebase Console
Make sure to configure the backends in the Firebase Console so the app can communicate:
1. **Firebase Authentication**:
   * Navigate to **Build** > **Authentication** > **Get Started**.
   * Enable the **Email/Password** sign-in provider.
2. **Cloud Firestore**:
   * Navigate to **Build** > **Firestore Database** > **Create database**.
   * Start in **Test Mode** (which allows reads/writes for testing) or set up production rules.
   * Select a database region close to your target users and click **Enable**.

---

## How it works in Kotlin (Differences from Web)

| Concept | Web SDK (JS) | Android SDK (Kotlin) |
|---|---|---|
| **Initialization** | `const app = initializeApp(config);` | Automatically initialized by Google Services plugin at app startup. |
| **Authentication** | `const auth = getAuth(app);` | `val auth = FirebaseAuth.getInstance()` |
| **Login** | `signInWithEmailAndPassword(auth, email, pass)` | `auth.signInWithEmailAndPassword(email, pass).addOnCompleteListener { task -> ... }` |
| **Firestore** | `const db = getFirestore(app);` | `val db = FirebaseFirestore.getInstance()` |
| **Write Document** | `addDoc(collection(db, "logs"), { ... })` | `db.collection("logs").add(mapOf("key" to "value"))` |

Inside the codebase, look at **`FirebaseManager.kt`** to see the full implementation wrapper. It handles the transition from offline Mock database logs to live Firebase syncs dynamically!
