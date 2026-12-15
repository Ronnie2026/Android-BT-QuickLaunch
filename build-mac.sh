#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

SDK_DIR="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
ANDROID_JAR="${ANDROID_JAR:-$(ls -1 "$SDK_DIR"/platforms/android-*/android.jar | sort -V | tail -n 1)}"
BUILD_TOOLS="${BUILD_TOOLS:-$(ls -1d "$SDK_DIR"/build-tools/* | sort -V | tail -n 1)}"
D8_JAR="$BUILD_TOOLS/lib/d8.jar"
APKSIGNER_JAR="$BUILD_TOOLS/lib/apksigner.jar"
AAPT_BIN="$BUILD_TOOLS/aapt"
ZIPALIGN_BIN="$BUILD_TOOLS/zipalign"

VERSION=$(python3 -c "import xml.etree.ElementTree as ET; r=ET.parse('launcher-app/AndroidManifest.xml').getroot(); print(r.attrib['{http://schemas.android.com/apk/res/android}versionName'])")
APK="dist/BT-QuickLaunch-v${VERSION}.apk"

SHERPA_DIR=".tools/sherpa-onnx"
SHERPA_JAR="$SHERPA_DIR/unpacked/classes.jar"
SHERPA_SO="$SHERPA_DIR/unpacked/jni/arm64-v8a/libsherpa-onnx-jni.so"
KOTLIN_JAR="$SHERPA_DIR/kotlin-stdlib.jar"

if [[ ! -f "$SHERPA_JAR" || ! -f "$SHERPA_SO" ]]; then
  mkdir -p "$SHERPA_DIR"
  echo "Downloading sherpa-onnx Android AAR..."
  curl -sL "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar" -o "$SHERPA_DIR/sherpa-onnx.aar"
  unzip -q -o "$SHERPA_DIR/sherpa-onnx.aar" -d "$SHERPA_DIR/unpacked"
fi
if [[ ! -f "$KOTLIN_JAR" ]]; then
  mkdir -p "$SHERPA_DIR"
  echo "Downloading kotlin-stdlib.jar..."
  curl -sL "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/1.9.24/kotlin-stdlib-1.9.24.jar" -o "$KOTLIN_JAR"
fi

rm -rf launcher-app/build/classes launcher-app/build/dex launcher-app/build/native
mkdir -p launcher-app/build/classes launcher-app/build/dex launcher-app/build/native/lib/arm64-v8a dist .keys

SOURCES=$(find launcher-app/src -name '*.java')
javac -encoding UTF-8 -source 8 -target 8 -cp "$ANDROID_JAR:$SHERPA_JAR:$KOTLIN_JAR" -d launcher-app/build/classes $SOURCES
CLASSES=$(find launcher-app/build/classes -name '*.class')
java -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 26 --lib "$ANDROID_JAR" --output launcher-app/build/dex $CLASSES "$SHERPA_JAR" "$KOTLIN_JAR"

"$AAPT_BIN" package -f -M launcher-app/AndroidManifest.xml -S launcher-app/res -A launcher-app/assets -I "$ANDROID_JAR" -F launcher-app/build/unsigned.apk
cp "$SHERPA_SO" launcher-app/build/native/lib/arm64-v8a/libsherpa-onnx-jni.so
jar uf launcher-app/build/unsigned.apk -C launcher-app/build/dex classes.dex
jar uf launcher-app/build/unsigned.apk -C launcher-app/build/native lib

"$ZIPALIGN_BIN" -f 4 launcher-app/build/unsigned.apk launcher-app/build/aligned.apk
if [[ ! -f ".keys/btquicklaunch.jks" ]]; then
  keytool -genkeypair -keystore .keys/btquicklaunch.jks -storepass android -keypass android -alias btquicklaunch -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=BT QuickLaunch Local Development'
fi
java -jar "$APKSIGNER_JAR" sign --ks .keys/btquicklaunch.jks --ks-pass pass:android --ks-key-alias btquicklaunch --out "$APK" launcher-app/build/aligned.apk
java -jar "$APKSIGNER_JAR" verify --verbose "$APK"
echo "Built $APK"
