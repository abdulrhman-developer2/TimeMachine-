#!/usr/bin/env bash
# Manual build of the Time Machine prototype WITHOUT Gradle.
#
# Used when the Gradle daemon cannot run (e.g. sandboxed environments where
# the daemon process is killed). The normal build is still Gradle:
#   ./gradlew assembleDebug
# This script reproduces it with the raw SDK tools:
#   aapt2 (resources) -> kotlinc/javac (code) -> d8 (dex) ->
#   zipalign -> apksigner.
#
# Requirements:
#   - JDK 17 (JAVA_HOME or java on PATH)
#   - Android SDK with platform android-35 and build-tools 35.0.0
#     (ANDROID_HOME, or ~/Android/sdk)
#   - Kotlin compiler 2.0.x (KOTLIN_HOME, or ~/tools/kotlinc)
#   - 0.1.4: ML Kit AARs in tools/mlkit/ (downloaded from
#     dl.google.com; see tools/mlkit/README.md if present). The script
#     extracts their classes.jar for the Kotlin/d8 classpath, merges
#     the OCR model assets from text-recognition-16.0.1.aar, and the
#     arm64 native library from text-recognition-bundled-common.
#     Gradle does all of this automatically; the manual build does it
#     by hand because it does not merge AARs.
#   - 0.1.6: tess-two AAR in tools/tesseract/ (see
#     tools/tesseract/README.md). Same treatment: classes.jar for the
#     classpath, arm64 native libraries (libtess, liblept, libjpgt,
#     libpngt), and ara.traineddata bundled as
#     assets/tessdata/ara.traineddata.
#
# Output: app/build/outputs/apk/debug/app-debug.apk  (signed, debug key)
# Release: BUILD_TYPE=release with TIMEMACHINE_RELEASE_KEYSTORE,
# TIMEMACHINE_RELEASE_PASSWORD_FILE (and optional TIMEMACHINE_RELEASE_ALIAS,
# default timemachine) pointing OUTSIDE this repository. No minification:
# not risking ML Kit / Tesseract reflection and JNI. The manifest has no
# android:debuggable, so the APK is non-debuggable.
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_DIR"

JAVA_HOME="${JAVA_HOME:-}"
if [ -z "$JAVA_HOME" ]; then
    JAVA_HOME="$(dirname "$(dirname "$(command -v java)")")"
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/sdk}"
KOTLIN_HOME="${KOTLIN_HOME:-$HOME/tools/kotlinc}"
BUILD_TOOLS="$ANDROID_HOME/build-tools/35.0.0"
PLATFORM_JAR="$ANDROID_HOME/platforms/android-35/android.jar"

for f in "$PLATFORM_JAR" "$BUILD_TOOLS/aapt2" "$BUILD_TOOLS/d8" "$BUILD_TOOLS/zipalign" "$BUILD_TOOLS/apksigner" "$KOTLIN_HOME/bin/kotlinc"; do
    [ -e "$f" ] || { echo "MISSING: $f" >&2; exit 1; }
done

BUILD_TYPE="${BUILD_TYPE:-debug}"
case "$BUILD_TYPE" in debug|release) ;; *) echo "BUILD_TYPE must be debug or release" >&2; exit 1;; esac
BUILD_DIR="$PROJECT_DIR/build/manual"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex"

echo "== 1. Compile resources (aapt2 compile)"
"$BUILD_TOOLS/aapt2" compile --dir app/src/main/res -o "$BUILD_DIR/compiled.zip"

echo "== 2. Link resources + manifest (aapt2 link)"
"$BUILD_TOOLS/aapt2" link -o "$BUILD_DIR/app.unaligned.apk" \
    --manifest app/src/main/AndroidManifest.xml \
    -I "$PLATFORM_JAR" \
    --java "$BUILD_DIR/gen" \
    --min-sdk-version 29 --target-sdk-version 35 \
    --version-code 13 --version-name 1.1.3 \
    --auto-add-overlay \
    "$BUILD_DIR/compiled.zip"

echo "== 2b. ML Kit AARs (0.1.4): extract classes.jar + model assets"
# AARs are library archives, not APKs: classes.jar is the code, assets/
# is the OCR model, jni/ is the native OCR pipeline. Gradle merges all
# of that automatically; here we do it by hand.
MLKIT_DIR="$PROJECT_DIR/tools/mlkit"
MLKIT_JARS="$BUILD_DIR/mlkit-jars"
mkdir -p "$MLKIT_JARS" "$BUILD_DIR/mlkit-assets" "$BUILD_DIR/mlkit-lib/arm64-v8a"
MLKIT_CP=""
for aar in "$MLKIT_DIR"/*.aar; do
    [ -e "$aar" ] || { echo "MISSING ML Kit AARs in $MLKIT_DIR" >&2; exit 1; }
    jar="$MLKIT_JARS/$(basename "$aar" .aar).jar"
    (cd "$MLKIT_JARS" && unzip -o -q "$aar" classes.jar && mv classes.jar "$jar")
    MLKIT_CP="$MLKIT_CP:$jar"
done
# Plain jars in tools/mlkit/ (e.g. androidx lifecycle-common-jvm, a KMP
# JVM artifact with no AAR) are copied in as-is.
for jarfile in "$MLKIT_DIR"/*.jar; do
    [ -e "$jarfile" ] || continue
    cp "$jarfile" "$MLKIT_JARS/"
    MLKIT_CP="$MLKIT_CP:$MLKIT_JARS/$(basename "$jarfile")"
done
# OCR model assets (Latin model) from the text-recognition AAR.
unzip -o -q "$MLKIT_DIR/text-recognition-16.0.1.aar" "assets/*" -d "$BUILD_DIR/mlkit-assets"
# Native OCR pipeline, arm64 only (Xiaomi 15T is arm64; see README).
unzip -o -q "$MLKIT_DIR/text-recognition-bundled-common-17.0.0.aar" \
    "jni/arm64-v8a/*.so" -d "$BUILD_DIR/mlkit-lib"
echo "ML Kit jars: $(ls "$MLKIT_JARS" | wc -l), assets: $(du -sh "$BUILD_DIR/mlkit-assets/assets" | cut -f1), native lib: $(ls -la "$BUILD_DIR/mlkit-lib/jni/arm64-v8a/" | tail -1)"

echo "== 2c. Tesseract AAR (0.1.6): extract classes.jar + arm64 .so + ara.traineddata"
# tess-two 9.1.0: TessBaseAPI (Java) + native libtess/liblept/libjpgt/
# libpngt (arm64 only, like ML Kit above). ara.traineddata is bundled
# as assets/tessdata/ara.traineddata — ArabicOcr copies it to the
# app's private files dir on first use (Tesseract needs a file path).
TESS_DIR="$PROJECT_DIR/tools/tesseract"
TESS_JARS="$BUILD_DIR/tess-jars"
mkdir -p "$TESS_JARS"
[ -e "$TESS_DIR/tess-two-9.1.0.aar" ] || { echo "MISSING tess-two AAR in $TESS_DIR" >&2; exit 1; }
[ -e "$TESS_DIR/ara.traineddata" ] || { echo "MISSING ara.traineddata in $TESS_DIR" >&2; exit 1; }
(cd "$TESS_JARS" && unzip -o -q "$TESS_DIR/tess-two-9.1.0.aar" classes.jar && mv classes.jar tess-two-9.1.0.jar)
TESS_CP=":$TESS_JARS/tess-two-9.1.0.jar"
unzip -o -q "$TESS_DIR/tess-two-9.1.0.aar" "jni/arm64-v8a/*.so" -d "$BUILD_DIR/mlkit-lib"
mkdir -p "$BUILD_DIR/mlkit-assets/assets/tessdata"
cp "$TESS_DIR/ara.traineddata" "$BUILD_DIR/mlkit-assets/assets/tessdata/ara.traineddata"
echo "Tesseract jar: $(ls "$TESS_JARS"), native libs: $(ls "$BUILD_DIR/mlkit-lib/jni/arm64-v8a/" | tr '\n' ' '), traineddata: $(du -h "$BUILD_DIR/mlkit-assets/assets/tessdata/ara.traineddata" | cut -f1)"

echo "== 3. Compile R.java"
find "$BUILD_DIR/gen" -name "*.java" > "$BUILD_DIR/java-sources.txt"
"$JAVA_HOME/bin/javac" -cp "$PLATFORM_JAR" -d "$BUILD_DIR/classes" @"$BUILD_DIR/java-sources.txt"

echo "== 4. Compile Kotlin sources"
find app/src/main/java -name "*.kt" > "$BUILD_DIR/kotlin-sources.txt"
"$KOTLIN_HOME/bin/kotlinc" -jvm-target 17 -cp "$PLATFORM_JAR:$BUILD_DIR/classes$MLKIT_CP$TESS_CP" \
    -d "$BUILD_DIR/classes" @"$BUILD_DIR/kotlin-sources.txt"

echo "== 5. Dex (d8)"
# Pass only .class files: d8 rejects the directory because kotlinc also
# emits META-INF/*.kotlin_module files ("Unsupported source file type").
find "$BUILD_DIR/classes" -name "*.class" > "$BUILD_DIR/class-files.txt"
# ML Kit jars go in as whole jars (d8 accepts .jar inputs).
"$BUILD_TOOLS/d8" --lib "$PLATFORM_JAR" --output "$BUILD_DIR/dex" \
    @"$BUILD_DIR/class-files.txt" "$KOTLIN_HOME/lib/kotlin-stdlib.jar" \
    "$MLKIT_JARS"/*.jar "$TESS_JARS"/*.jar

echo "== 6. Add dex + ML Kit/Tesseract assets + native libs to APK (aapt2 has no 'add'; APK is a zip)"
python3 - "$BUILD_DIR/app.unaligned.apk" "$BUILD_DIR/dex" "$BUILD_DIR/mlkit-assets" "$BUILD_DIR/mlkit-lib" <<'PY'
import sys, zipfile, glob, os
apk, dex_dir, assets_dir, lib_dir = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
with zipfile.ZipFile(apk, 'a') as z:
    for dex in sorted(glob.glob(os.path.join(dex_dir, 'classes*.dex'))):
        # Stored (not deflated): zipalign can then align it, as in real APKs.
        z.write(dex, os.path.basename(dex), compress_type=zipfile.ZIP_STORED)
    # OCR model assets (mlkit-google-ocr-models/...) — deflated is fine.
    for root, _, files in os.walk(os.path.join(assets_dir, 'assets')):
        for f in files:
            full = os.path.join(root, f)
            arc = os.path.relpath(full, assets_dir)
            z.write(full, arc, compress_type=zipfile.ZIP_DEFLATED)
    # Native OCR pipeline — stored (not compressed) so the system can
    # load it directly from the APK, as in real APKs.
    for root, _, files in os.walk(os.path.join(lib_dir, 'jni')):
        for f in files:
            full = os.path.join(root, f)
            arc = 'lib/' + os.path.relpath(full, os.path.join(lib_dir, 'jni'))
            z.write(full, arc, compress_type=zipfile.ZIP_STORED)
print("dex added:", sorted(os.path.basename(p) for p in glob.glob(os.path.join(dex_dir, 'classes*.dex'))))
PY

echo "== 7. Align (zipalign)"
"$BUILD_TOOLS/zipalign" -f 4 "$BUILD_DIR/app.unaligned.apk" "$BUILD_DIR/app-$BUILD_TYPE.apk"

echo "== 8. Sign ($BUILD_TYPE key)"
if [ "$BUILD_TYPE" = "release" ]; then
    : "${TIMEMACHINE_RELEASE_KEYSTORE:?release keystore path required (outside repo)}"
    : "${TIMEMACHINE_RELEASE_PASSWORD_FILE:?release password file required (outside repo)}"
    [ -f "$TIMEMACHINE_RELEASE_KEYSTORE" ] || { echo "MISSING release keystore" >&2; exit 1; }
    [ -f "$TIMEMACHINE_RELEASE_PASSWORD_FILE" ] || { echo "MISSING release password file" >&2; exit 1; }
    # apksigner consumes one line per password from a file, so give it a
    # private temporary copy with the (same) password on two lines.
    PW_TMP="$(mktemp)"; chmod 600 "$PW_TMP"
    head -n 1 "$TIMEMACHINE_RELEASE_PASSWORD_FILE" > "$PW_TMP"
    head -n 1 "$TIMEMACHINE_RELEASE_PASSWORD_FILE" >> "$PW_TMP"
    "$BUILD_TOOLS/apksigner" sign --ks "$TIMEMACHINE_RELEASE_KEYSTORE" \
        --ks-key-alias "${TIMEMACHINE_RELEASE_ALIAS:-timemachine}" \
        --ks-pass "file:$PW_TMP" --key-pass "file:$PW_TMP" \
        --v2-signing-enabled true --v3-signing-enabled true \
        "$BUILD_DIR/app-$BUILD_TYPE.apk"
    rm -f "$PW_TMP"
else
# The debug keystore lives OUTSIDE the wiped build dir on purpose, so the
# same key signs every debug build and debug updates install over each other.
KEYSTORE="$PROJECT_DIR/.debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
    "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KEYSTORE" \
        -alias androiddebugkey -storepass android -keypass android \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US" -noprompt
fi
"$BUILD_TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
    --key-pass pass:android "$BUILD_DIR/app-$BUILD_TYPE.apk"
fi

echo "== 9. Verify"
"$BUILD_TOOLS/apksigner" verify --verbose "$BUILD_DIR/app-$BUILD_TYPE.apk"
# NOTE: do not pipe aapt2 into head here — with `set -o pipefail` a
# SIGPIPE from head can abort the script before the copy step below.
"$BUILD_TOOLS/aapt2" dump badging "$BUILD_DIR/app-$BUILD_TYPE.apk" > "$BUILD_DIR/badging.txt"
head -8 "$BUILD_DIR/badging.txt"

OUT_DIR="$PROJECT_DIR/app/build/outputs/apk/$BUILD_TYPE"
mkdir -p "$OUT_DIR"
cp "$BUILD_DIR/app-$BUILD_TYPE.apk" "$OUT_DIR/app-$BUILD_TYPE.apk"
echo
echo "APK ready: $OUT_DIR/app-$BUILD_TYPE.apk"
ls -la "$OUT_DIR/app-$BUILD_TYPE.apk"
