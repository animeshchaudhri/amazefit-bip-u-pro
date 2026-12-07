#!/usr/bin/env bash
# Builds hermes-watch.apk with the plain Android SDK tools (no Gradle / Android Studio needed).
# Needs: Android SDK (build-tools 35.0.0, platforms/android-35) and a JDK 17+.
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-/c/Users/$USERNAME/AppData/Local/Android/Sdk}"
BT="$SDK/build-tools/35.0.0"
JAR="$SDK/platforms/android-35/android.jar"
JBIN="${JAVA_HOME:+$JAVA_HOME/bin/}"
PY="$(command -v python || command -v python3)"

rm -rf build && mkdir -p build/gen build/classes build/dex
echo "[1/6] resources";  "$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$JAR" --manifest AndroidManifest.xml --java build/gen \
    --min-sdk-version 29 --target-sdk-version 34 --version-code 4 --version-name 1.3 build/res.zip
echo "[2/6] javac";      "${JBIN}javac" --release 8 -classpath "$JAR" -encoding UTF-8 -Xlint:-options \
    -d build/classes $(find src build/gen -name '*.java')
"${JBIN}jar" cf build/classes.jar -C build/classes .
echo "[3/6] dex";        "$BT/d8.bat" --release --min-api 29 --lib "$JAR" --output build/dex build/classes.jar
echo "[4/6] package";    "$PY" - <<'PYEOF'
import zipfile
with zipfile.ZipFile("build/unsigned.apk", "a", zipfile.ZIP_DEFLATED) as z:
    z.write("build/dex/classes.dex", "classes.dex")
PYEOF
echo "[5/6] align";      "$BT/zipalign.exe" -f -p 4 build/unsigned.apk build/aligned.apk
if [ ! -f hermes-watch.keystore ]; then
    "${JBIN}keytool" -genkeypair -keystore hermes-watch.keystore -alias hermeswatch -keyalg RSA -keysize 2048 \
        -validity 10000 -storepass android -keypass android -dname "CN=Hermes Watch" >/dev/null 2>&1
fi
echo "[6/6] sign";       "$BT/apksigner.bat" sign --ks hermes-watch.keystore --ks-pass pass:android \
    --out hermes-watch.apk build/aligned.apk
echo "OK -> $(pwd)/hermes-watch.apk"
