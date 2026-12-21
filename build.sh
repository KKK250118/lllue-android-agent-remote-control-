#!/usr/bin/env bash
# Build lllue-bridge.apk with aapt2 + javac + d8 + apksigner (no Gradle).
# Token is read from ~/.config/lllue-bridge/env and injected into a generated
# source file in a temp dir; it is never written into this source tree.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
TOOLCHAIN="${TOOLCHAIN:-$HOME/workspace/android-toolchain}"
if [ -d "$TOOLCHAIN/jdk" ]; then
  export JAVA_HOME="$TOOLCHAIN/jdk"
  export PATH="$JAVA_HOME/bin:$PATH"
fi
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$TOOLCHAIN/sdk}}"
BUILD_TOOLS="${BUILD_TOOLS:-$SDK/build-tools/34.0.0}"
ANDROID_JAR="${ANDROID_JAR:-$SDK/platforms/android-34/android.jar}"
ENV_FILE="$HOME/.config/lllue-bridge/env"
KEYSTORE="$HOME/.config/lllue-bridge/keystore.jks"
OUT_DIR="${OUT_DIR:-$ROOT/dist}"
OUT_APK="$OUT_DIR/lllue-bridge.apk"

[ -f "$ENV_FILE" ] || { echo "missing $ENV_FILE" >&2; exit 1; }
# shellcheck disable=SC1090
. "$ENV_FILE"
: "${BRIDGE_TOKEN:?}" "${KEYSTORE_PASS:?}"

WORK="$(mktemp -d /tmp/lllue-bridge-build.XXXXXX)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/gen/com/lllue/bridge" "$WORK/classes" "$WORK/dex" "$WORK/deps" "$OUT_DIR"

# Shizuku API 13.1.5 AARs (Maven Central, kept in deps/): extract classes.jar.
DEP_JARS=""
for aar in "$ROOT"/deps/*.aar; do
  name="$(basename "$aar" .aar)"
  mkdir -p "$WORK/deps/$name"
  (cd "$WORK/deps/$name" && unzip -o -q "$aar" classes.jar)
  DEP_JARS="$DEP_JARS:$WORK/deps/$name/classes.jar"
done
DEP_JARS="${DEP_JARS#:}"

# AIDL (shell UserService interface).
"$BUILD_TOOLS/aidl" -I"$ROOT/src" -o"$WORK/gen" \
  "$ROOT/src/com/lllue/bridge/IShellService.aidl"

# Generated token class (temp dir only).
cat > "$WORK/gen/com/lllue/bridge/BridgeToken.java" <<EOF
package com.lllue.bridge;
final class BridgeToken {
    static final String TOKEN = "$BRIDGE_TOKEN";
    private BridgeToken() {}
}
EOF

# Keystore (created once, kept outside the source tree).
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -alias lllue-bridge \
    -keyalg RSA -keysize 2048 -validity 3650 \
    -dname "CN=lllueBridge, O=lllue, C=CN" \
    -storepass "$KEYSTORE_PASS" -keypass "$KEYSTORE_PASS" >/dev/null 2>&1
  chmod 600 "$KEYSTORE"
fi

# Resources + manifest.
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/res" -o "$WORK/res.zip"
"$BUILD_TOOLS/aapt2" link -o "$WORK/unsigned.apk" \
  -I "$ANDROID_JAR" --manifest "$ROOT/AndroidManifest.xml" \
  --java "$WORK/gen" "$WORK/res.zip"

# Compile Java.
find "$ROOT/src" "$WORK/gen" -name '*.java' > "$WORK/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
  -classpath "$DEP_JARS" \
  -d "$WORK/classes" @"$WORK/sources.txt"

# Dex.
# shellcheck disable=SC2086
"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api 30 \
  --output "$WORK/dex" $(find "$WORK/classes" -name '*.class') \
  $(echo "$DEP_JARS" | tr ':' ' ')

# Package, align, sign.
cd "$WORK/dex" && zip -q "$WORK/unsigned.apk" classes.dex
"$BUILD_TOOLS/zipalign" -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
"$BUILD_TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-key-alias lllue-bridge \
  --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEYSTORE_PASS" \
  --out "$OUT_APK" "$WORK/aligned.apk"

"$BUILD_TOOLS/apksigner" verify "$OUT_APK"
"$BUILD_TOOLS/aapt2" dump badging "$OUT_APK" | awk 'NR<=3'
# Zip with bridge.apk inside (chat attachments may strip the .apk suffix).
rm -f "$OUT_DIR/bridge.zip"
cp "$OUT_APK" "$WORK/bridge.apk"
(cd "$WORK" && zip -q "$OUT_DIR/bridge.zip" bridge.apk)

ls -lh "$OUT_APK" "$OUT_DIR/bridge.zip"
sha256sum "$OUT_APK" "$OUT_DIR/bridge.zip"
