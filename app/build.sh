#!/bin/bash
# Build the ハウス (v2.0) APK without Gradle.
# Expects: JDK 17 (JAVA_HOME or ~/workspace/tools/jdk/*) and an Android SDK
# with platform android-34 + build-tools 34.0.0 (ANDROID_SDK_ROOT or
# ~/workspace/tools/android-sdk). See ../BUILD_WITH_MUSE.md for setup.
set -euo pipefail

JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ]; then
  for d in ~/workspace/tools/jdk/*/; do [ -x "${d}bin/javac" ] && JDK="${d%/}" && break; done
fi
if [ -z "$JDK" ] || [ ! -x "$JDK/bin/javac" ]; then
  echo "Error: JDK 17 not found. Set JAVA_HOME or install to ~/workspace/tools/jdk/" >&2
  exit 1
fi

SDK="${ANDROID_SDK_ROOT:-$HOME/workspace/tools/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
PROJ="$(cd "$(dirname "$0")" && pwd)"
OUT="$PROJ/out"
export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"

rm -rf "$OUT/classes" "$OUT/dex"
mkdir -p "$OUT/classes" "$OUT/dex"
cd "$PROJ"

# Personal signing key: generated locally on first build, never shared.
# Backward-compatible: if an existing v1.0 personal.keystore exists without
# .keystore.pass, fall back to the legacy "android" password.
KS="$PROJ/personal.keystore"
KS_PASS_FILE="$PROJ/.keystore.pass"

if [ -n "${HOUSE_KS_PASS:-}" ]; then
  KS_PASS="$HOUSE_KS_PASS"
elif [ -f "$KS_PASS_FILE" ]; then
  KS_PASS="$(cat "$KS_PASS_FILE")"
elif [ -f "$KS" ]; then
  KS_PASS="android"
else
  # Read exact 16 bytes (32 hex chars) without triggering SIGPIPE under pipefail
  KS_PASS="$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
  umask 077
  printf '%s' "$KS_PASS" > "$KS_PASS_FILE"
  chmod 600 "$KS_PASS_FILE"
  keytool -genkeypair -keystore "$KS" -storepass "$KS_PASS" \
    -keypass "$KS_PASS" -alias personalkey -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=House,O=Personal,C=JP" >/dev/null 2>&1
fi

# 1) Compile resources (icon), then link resources + manifest into unsigned APK
"$BT/aapt2" compile --dir "$PROJ/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$PROJ/AndroidManifest.xml" \
  --min-sdk-version 26 --target-sdk-version 34 \
  "$OUT/res.zip"

# 2) Compile Java
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -cp "$ANDROID_JAR" \
  -d "$OUT/classes" "$PROJ"/*.java

# 3) Dex
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

# 4) Add dex, align, sign
(cd "$OUT/dex" && "$JDK/bin/jar" uf "$OUT/unsigned.apk" classes.dex)
"$BT/zipalign" -p -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" --out "$OUT/house.apk" "$OUT/aligned.apk"

"$BT/apksigner" verify --print-certs "$OUT/house.apk" | head -3
"$BT/aapt2" dump badging "$OUT/house.apk" | head -6
ls -la "$OUT/house.apk"
