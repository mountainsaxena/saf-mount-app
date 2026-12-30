#!/bin/bash
# Manual APK build for MountFS — no Gradle daemon needed.
# Uses: aapt2 (resources) + kotlinc (Kotlin) + d8 (dex) + zipalign + apksigner.
set -e
set -o pipefail

export JAVA_HOME=~/jdk17
export PATH=~/jdk17/bin:$PATH

APP=~/workspace/saf-mount-app
OUT=/tmp/apkbuild
DEPS=~/build-deps
KOTLINC=/tmp/kotlinc/kotlinc/bin/kotlinc
BT=~/android-sdk/build-tools/34.0.0
ANDROID_JAR=~/android-sdk/platforms/android-34/android.jar
STDLIB=/tmp/kotlinc/kotlinc/lib/kotlin-stdlib.jar

rm -rf "$OUT"
mkdir -p "$OUT/compiled_res" "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "== 1. aapt2 compile (resources)"
"$BT/aapt2" compile --dir "$APP/app/src/main/res" -o "$OUT/compiled_res.zip"

echo "== 2. aapt2 link (base APK + R.java)"
"$BT/aapt2" link -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$APP/app/src/main/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 1 \
  --version-name "1.0" \
  "$OUT/compiled_res.zip"

echo "== 3. kotlinc"
CP="$ANDROID_JAR:$DEPS/jcifs-ng-2.1.9.jar:$DEPS/slf4j-api-1.7.32.jar:$DEPS/bcprov-jdk15on-1.69.jar:$DEPS/javax.servlet-api-3.1.0.jar:$DEPS/libaums-classes.jar:$STDLIB"
# shellcheck disable=SC2046
"$KOTLINC" $(find "$APP/app/src/main/java" "$OUT/gen" -name "*.kt" -o -name "*.java") \
  -cp "$CP" -d "$OUT/classes" -jvm-target 17 -no-stdlib -no-reflect 2>&1 | grep -v "^warning:" || true
CLASS_COUNT=$(find "$OUT/classes" -name '*.class' | wc -l)
echo "   classes: $CLASS_COUNT"
if [ "$CLASS_COUNT" -eq 0 ]; then echo "KOTLINC FAILED"; exit 1; fi

echo "== 4. d8 (dex)"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name "*.class") \
  "$DEPS/jcifs-ng-2.1.9.jar" "$DEPS/slf4j-api-1.7.32.jar" \
  "$DEPS/bcprov-jdk15on-1.69.jar" "$DEPS/javax.servlet-api-3.1.0.jar" \
  "$DEPS/libaums-classes.jar" "$STDLIB" 2>&1 | tail -3
ls -la "$OUT/dex"

echo "== 5. add classes.dex to APK"
cp "$OUT/base.apk" "$OUT/app.apk"
(cd "$OUT/dex" && zip -q "$OUT/app.apk" classes.dex)

echo "== 6. zipalign"
"$BT/zipalign" -f 4 "$OUT/app.apk" "$OUT/app-aligned.apk"

echo "== 7. sign (debug key)"
if [ ! -f "$OUT/debug.keystore" ]; then
  keytool -genkeypair -keystore "$OUT/debug.keystore" -alias androiddebugkey \
    -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10950 \
    -dname "CN=Android Debug,O=Android,C=US" 2>/dev/null
fi
"$BT/apksigner" sign --ks "$OUT/debug.keystore" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$OUT/mountfs-debug.apk" "$OUT/app-aligned.apk"

echo "== 8. verify"
"$BT/apksigner" verify --print-certs "$OUT/mountfs-debug.apk" | head -4
ls -la "$OUT/mountfs-debug.apk"
echo BUILD_OK
