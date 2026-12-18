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

KOTLINC_BIN="${KOTLINC_BIN:-$(command -v kotlinc || true)}"
if [[ -z "$KOTLINC_BIN" ]]; then
  echo "ERROR: kotlinc not found. Install with: brew install kotlin" >&2
  exit 1
fi
KOTLIN_HOME="$(cd "$(dirname "$(readlink -f "$KOTLINC_BIN")")/.." && pwd)"
KOTLIN_STDLIB="$KOTLIN_HOME/libexec/lib/kotlin-stdlib.jar"
if [[ ! -f "$KOTLIN_STDLIB" ]]; then
  KOTLIN_STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
fi
if [[ ! -f "$KOTLIN_STDLIB" ]]; then
  echo "ERROR: kotlin-stdlib.jar not found under $KOTLIN_HOME" >&2
  exit 1
fi

VERSION=$(python3 -c "import xml.etree.ElementTree as ET; r=ET.parse('launcher-app/AndroidManifest.xml').getroot(); print(r.attrib['{http://schemas.android.com/apk/res/android}versionName'])")
APK="dist/BT-QuickLaunch-v${VERSION}.apk"

rm -rf launcher-app/build/classes launcher-app/build/dex launcher-app/build/assets
mkdir -p launcher-app/build/classes launcher-app/build/dex launcher-app/build/assets dist .keys

cp -R launcher-app/assets/* launcher-app/build/assets/

KT_SOURCES=$(find launcher-app/src -name '*.kt')
JAVA_SOURCES=$(find launcher-app/src -name '*.java')

if [[ -n "$KT_SOURCES" ]]; then
  "$KOTLINC_BIN" -jvm-target 1.8 -cp "$ANDROID_JAR" -d launcher-app/build/classes $KT_SOURCES $JAVA_SOURCES
fi
javac -encoding UTF-8 -source 8 -target 8 -cp "$ANDROID_JAR:launcher-app/build/classes" -d launcher-app/build/classes $JAVA_SOURCES

CLASSES=$(find launcher-app/build/classes -name '*.class')
java -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 26 --lib "$ANDROID_JAR" --output launcher-app/build/dex $CLASSES "$KOTLIN_STDLIB"

"$AAPT_BIN" package -f -M launcher-app/AndroidManifest.xml -S launcher-app/res -A launcher-app/build/assets -I "$ANDROID_JAR" -F launcher-app/build/unsigned.apk
jar uf launcher-app/build/unsigned.apk -C launcher-app/build/dex classes.dex

"$ZIPALIGN_BIN" -f 4 launcher-app/build/unsigned.apk launcher-app/build/aligned.apk
if [[ ! -f ".keys/btquicklaunch.jks" ]]; then
  keytool -genkeypair -keystore .keys/btquicklaunch.jks -storepass android -keypass android -alias btquicklaunch -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=BT QuickLaunch Local Development'
fi
java -jar "$APKSIGNER_JAR" sign --ks .keys/btquicklaunch.jks --ks-pass pass:android --ks-key-alias btquicklaunch --out "$APK" launcher-app/build/aligned.apk
java -jar "$APKSIGNER_JAR" verify --verbose "$APK"
ls -lh "$APK"
echo "Built $APK"
