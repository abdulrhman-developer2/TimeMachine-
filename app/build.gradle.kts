plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.abdulrhman.timemachine"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.abdulrhman.timemachine"
        // minSdk 29 (Android 10): MediaProjection must run in a foreground
        // service from API 29, and MediaRecorder.setNextOutputFile needs 26+.
        minSdk = 29
        // targetSdk 35 (Android 15): the newest target this prototype was
        // written against. NOTE: Google Play requires targetSdk 36 for new
        // apps since 31 Aug 2026, but this prototype is sideload-only and
        // is NOT published to Play, so 35 is intentional here.
        targetSdk = 35
        versionCode = 13
        versionName = "1.1.3"
    }

    buildTypes {
        release {
            // No minification/obfuscation: not risking ML Kit / Tesseract reflection and JNI for size.
            isMinifyEnabled = false
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// Deliberately no AndroidX dependencies: the app uses framework APIs only,
// so it can also be built without Gradle — see tools/manual-build.sh.
// 0.1.4 exception: ML Kit on-device text recognition (bundled Latin
// model). The manual build pulls the same AARs from tools/mlkit/; the
// Gradle build uses this dependency instead.
// 0.1.6: Tesseract (tess-two) for on-device Arabic OCR — ML Kit has
// no Arabic model. The manual build vendors the same AAR in
// tools/tesseract/; the Gradle build uses this dependency instead.
// The Arabic language data (ara.traineddata) ships as an asset in
// app/src/main/assets/tessdata/ for both builds.
dependencies {
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.rmtheis:tess-two:9.1.0")
}
