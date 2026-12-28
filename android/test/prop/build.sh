#!/usr/bin/env bash
# android/test/prop/build.sh OUTPUT.apk: the app the emulator test acts on.
set -euo pipefail
out=$(mkdir -p "$(dirname "${1:?output}")" && cd "$(dirname "$1")" && pwd)/$(basename "$1")
cd "$(dirname "$0")"
tools=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
platform=$(ls -d "$ANDROID_HOME"/platforms/android-3[5-9]* | sort -V | tail -1)/android.jar
b=$(mktemp -d); trap 'rm -rf "$b"' EXIT
mkdir "$b/classes" "$b/apk"
"$tools/aapt2" link -o "$b/base.apk" -I "$platform" --manifest AndroidManifest.xml --min-sdk-version 29 --target-sdk-version 35
javac -nowarn -encoding UTF-8 --release 11 -cp "$platform" -d "$b/classes" src/app/prop/*.java
"$tools/d8" --min-api 29 --lib "$platform" --output "$b/apk" $(find "$b/classes" -name '*.class')
(cd "$b/apk" && zip -qr "$b/base.apk" .)
"$tools/zipalign" -f 4 "$b/base.apk" "$b/aligned.apk"
keytool -genkeypair -keystore "$b/k" -storepass throwaway -alias k -keyalg EC -dname CN=prop >/dev/null 2>&1
"$tools/apksigner" sign --ks "$b/k" --ks-pass pass:throwaway --out "$out" "$b/aligned.apk"
