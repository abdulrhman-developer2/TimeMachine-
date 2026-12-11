# Tesseract libraries for the manual build (0.1.6)

The Gradle build resolves the library from Maven Central automatically
(`com.rmtheis:tess-two:9.1.0`). The manual build
(`tools/manual-build.sh`) cannot resolve Maven dependencies, so the AAR
and the Arabic language data are vendored here. They were downloaded
from Maven Central / GitHub in December 2026.

## What each file is

| File | Why it is here |
|---|---|
| `tess-two-9.1.0.aar` | Tesseract OCR for Android (tess-two 9.1.0, Tesseract 5.x). Its `classes.jar` is the Java API (`com.googlecode.tesseract.android.TessBaseAPI`); its `jni/arm64-v8a/*.so` are the native libraries (`libtess.so`, `liblept.so`, `libjpgt.so`, `libpngt.so`). The script keeps `arm64-v8a` only. |
| `ara.traineddata` | Arabic language data for Tesseract (`tessdata_fast` variant, ~1.4 MB). Copied into the APK as `assets/tessdata/ara.traineddata`; at first use the app copies it to its private files dir (`filesDir/tessdata/`), because Tesseract can only read language data from a real file path, not from APK assets. |

## Hashes (verify after re-downloading)

- `tess-two-9.1.0.aar` — SHA-256 `99f307367539699e3fddd09e0f27f24af14655c545b7b8ccea29277266c10ad8`
- `ara.traineddata` — SHA-256 `e3206d3dc87fd50c24a0fb9f01838615911d25168f4e64415244b67d2bb3e729`

Sources:

- https://repo1.maven.org/maven2/com/rmtheis/tess-two/9.1.0/tess-two-9.1.0.aar
- https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/ara.traineddata

## Limits — read before upgrading

- **Arabic only, fast model.** `ara.traineddata` comes from
  `tessdata_fast`: quick, but less accurate than the `best` model,
  especially on small text, low contrast, or decorative fonts. Latin
  text is still read by ML Kit (see `tools/mlkit/README.md`); the two
  engines' results are merged per frame.
- **arm64-v8a only.** The native libraries are packaged for arm64
  (Xiaomi 15T). A 32-bit-only phone would install the APK but Arabic
  OCR would report "unavailable"; Latin OCR and search without OCR
  still work.
- **No internet.** The language data ships inside the APK, so Arabic
  OCR needs no download. The app still has no INTERNET permission.
- **Slower first run.** Tesseract takes a few seconds per frame on a
  phone (vs ~0.5–2 s for ML Kit), so the first full indexing pass over
  a day of segments takes longer. The index persists, so later runs
  only cover new segments.
