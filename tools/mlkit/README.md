# ML Kit libraries for the manual build (0.1.4)

The Gradle build resolves these from Google Maven automatically
(`com.google.mlkit:text-recognition:16.0.1`). The manual build
(`tools/manual-build.sh`) cannot resolve Maven dependencies, so the
AAR/JAR files are vendored here. They were downloaded from
`https://dl.google.com/dl/android/maven2/` in December 2026.

## What each file is

| File | Why it is here |
|---|---|
| `text-recognition-16.0.1.aar` | ML Kit text recognition, bundled Latin model. Its `assets/mlkit-google-ocr-models/` (Latin CTC model) are merged into the APK; its classes.jar is almost empty. |
| `text-recognition-bundled-common-17.0.0.aar` | The bundled OCR pipeline: `jni/*/libmlkit_google_ocr_pipeline.so` (the script keeps `arm64-v8a` only) + implementation classes. |
| `play-services-mlkit-text-recognition-19.0.1.aar` | `TextRecognizerOptions` (Latin). |
| `play-services-mlkit-text-recognition-common-19.1.0.aar` | The public API: `TextRecognition`, `TextRecognizer`, `Text`. |
| `mlkit-common-18.11.0.aar` | ML Kit core (`MlKit`, `MlKitInitProvider`, component discovery). Its manifest entries (provider + service) are declared by hand in the app's `AndroidManifest.xml` because the manual build does not merge AAR manifests. |
| `vision-common-17.3.0.aar` | `InputImage`. |
| `vision-interfaces-16.3.0.aar` | `com.google.mlkit.vision.interfaces.Detector` (supertype of `TextRecognizer`). |
| `play-services-base-18.5.0.aar`, `play-services-basement-18.4.0.aar`, `play-services-tasks-18.2.0.aar` | Google Play Services Tasks API (`Task`, `Tasks.await`) and common internals. |
| `lifecycle-common-jvm-2.8.7.jar` | `androidx.lifecycle.LifecycleObserver` (supertype of `TextRecognizer`). A plain JVM jar — the `lifecycle-common` KMP metadata jar has no JVM classes, and `lifecycle-runtime` 2.8.x AARs are empty stubs. |
| `firebase-encoders-16.1.0.jar` | `com.google.firebase.encoders.config.Configurator` — required by ML Kit's internal event logging; without it d8 warns and the recogniser can fail at runtime. |
| `firebase-encoders-json-17.1.0.aar` | JSON encoder used by the same logging path. |
| `firebase-components-16.1.0.aar` | Component discovery framework used by ML Kit core. |

## Limits — read before upgrading

- **Latin script only.** There is no Arabic ML Kit text-recognition
  model (`text-recognition-arabic` does not exist; the bundled model
  is `Latn_ctc`). Arabic on screen is NOT recognised. Arabic search
  works through notification titles, pinned notes, and app names.
- **arm64-v8a only.** The native OCR library is packaged for arm64
  (Xiaomi 15T). A 32-bit-only phone would install the APK but OCR
  would report "unavailable"; search without OCR still works.
- **No internet.** The bundled model ships inside the APK, so OCR
  needs no download and no Play Services model. The app still has no
  INTERNET permission.
- d8 still prints a few warnings about missing `androidx.core`,
  `androidx.fragment`, and `kotlinx.coroutines` types — those are
  only needed by Play Services error-dialog UI and lifecycle
  coroutines, code paths the bundled recogniser never runs.
