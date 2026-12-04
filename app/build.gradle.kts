import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
  alias(libs.plugins.google.services)
}

val localProperties = Properties().apply {
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        localPropertiesFile.inputStream().use { load(it) }
    }
}


android {
    namespace = "com.example.drishya"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.example.drishya"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        // Secrets live in local.properties (gitignored) and are injected as BuildConfig
        // fields — never hardcoded in source, never committed.
        // Phone OTP is Firebase Phone Auth only (Blaze plan); the previous Twilio and
        // MSG91 fallbacks are gone, so no SMS-provider credentials are needed here.
        // Floor-plan ingestion runs on OpenAI (vision) via the ingestFloorPlan Cloud
        // Function. The OpenAI key lives in Secret Manager on the server
        // (`firebase functions:secrets:set OPENAI_API_KEY`) — it is deliberately NOT a
        // BuildConfig field, because anything in the APK can be extracted.
        // The Maps key does ship in the APK (Google SDKs need it client-side); lock it to
        // this app's package + SHA-1 in Google Cloud — see GoogleApiHeaders.kt.
        val mapsApiKey = localProperties.getProperty("maps.api.key") ?: ""

        buildConfigField("String", "MAPS_API_KEY", "\"$mapsApiKey\"")

        // Cloud Vision ("read this") uses its own key when one is set, otherwise the Maps
        // key — whichever Google Cloud key has the Cloud Vision API enabled.
        val visionApiKey = localProperties.getProperty("vision.api.key")?.takeIf { it.isNotBlank() } ?: mapsApiKey
        buildConfigField("String", "VISION_API_KEY", "\"$visionApiKey\"")

        // Same key surfaced as a manifest placeholder for any Google Maps SDK component
        // added later (the SDK reads it from a meta-data tag, not BuildConfig).
        manifestPlaceholders["mapsApiKey"] = mapsApiKey
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
      compose = true
      aidl = false
      buildConfig = true
      shaders = false
    }

    testOptions {
      // Pure-logic classes (IndoorMap/IndoorRouter/PathFinder) run as fast JVM tests;
      // stubbed android.util.Log calls become no-ops instead of throwing.
      unitTests.isReturnDefaultValues = true
    }

    packaging {
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
      }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation("androidx.compose.material:material-icons-core")
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  // Real org.json on the test classpath (android.jar only ships throwing stubs),
  // so IndoorMap can be constructed from JSON strings in JVM tests.
  testImplementation("org.json:json:20240303")

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Outdoor map rendering (Maps SDK + its Compose wrapper)
  implementation(libs.play.services.maps)
  implementation(libs.maps.compose)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)

  // Drishya Context-Aware Assistive Navigation System dependencies
  implementation(libs.play.services.location)
  implementation(libs.play.services.auth)
  implementation(libs.mlkit.objectdetection)
  implementation(libs.mlkit.text.recognition)
  // Hindi signage for "read this" (bundled on-device model; also reads Latin script)
  implementation(libs.mlkit.text.recognition.devanagari)
  implementation(libs.mlkit.face.detection)
  implementation(libs.tensorflow.lite)

  // CameraX dependencies
  implementation(libs.camerax.camera2)
  implementation(libs.camerax.lifecycle)
  implementation(libs.camerax.view)

  // Firebase dependencies
  implementation(platform(libs.firebase.bom))
  implementation(libs.firebase.auth)
  implementation(libs.firebase.firestore)
  implementation(libs.firebase.functions)
}

