#!/usr/bin/env bash
# android/build.sh VERSION OUTPUT.apk
# Builds the phone app with Android's own command-line tools: no Gradle, no libraries.
# Needs ANDROID_HOME, an NDK (ANDROID_NDK_HOME) and Rust. ABIS="arm64-v8a x86_64" chooses targets.
# ENGINES=folder uses engines built before, named anyphone-android-arm64 and so on (see
# scripts/build-devices.sh); then neither the NDK nor Rust is needed.
# RESOURCES=android.jar links resources against another platform, for older resource compilers.
# Signing: ANYPHONE_KEYSTORE and ANYPHONE_KEYSTORE_PASSWORD; without them a throwaway key is made.
set -euo pipefail
version=${1:?version} out=$(mkdir -p "$(dirname "${2:?output}")" && cd "$(dirname "$2")" && pwd)/$(basename "$2")
cd "$(dirname "$0")"
tools=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
platform=$(ls -d "$ANDROID_HOME"/platforms/android-3[5-9]* | sort -V | tail -1)/android.jar
b=$(mktemp -d); trap 'rm -rf "$b"' EXIT
mkdir -p "$b/classes" "$b/gen" "$b/apk"

for abi in ${ABIS:-arm64-v8a}; do
  mkdir -p "$b/apk/lib/$abi"
  # Named like a library because Android only unpacks, and lets apps run, what looks like one.
  engine=$b/apk/lib/$abi/libanyphone.so
  if [ -n "${ENGINES:-}" ]; then
    cp "$ENGINES/anyphone-android-${abi%%-*}" "$engine"
    continue
  fi
  ndk=$(ls -d "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin)
  case $abi in
    arm64-v8a) target=aarch64-linux-android ;;
    x86_64) target=x86_64-linux-android ;;
  esac
  name=$(echo "$target" | tr a-z- A-Z_) cc="$ndk/${target}29-clang"
  env "CARGO_TARGET_${name}_LINKER=$cc" "CC_${target//-/_}=$cc" "AR_${target//-/_}=$ndk/llvm-ar" \
    "CARGO_TARGET_${name}_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix=$HOME=/build" \
    "CFLAGS_${target//-/_}=-ffile-prefix-map=$HOME=/build" \
    cargo build --release -p anyphone --target "$target"
  cp "../target/$target/release/anyphone" "$engine"
done

"$tools/aapt2" compile --dir res -o "$b/res.zip"
mkdir -p "$b/assets/fonts" && cp ../design/fonts/* "$b/assets/fonts/"
cp ../LICENSE ../NOTICE "$b/assets/"
"$tools/aapt2" link -o "$b/base.apk" -A "$b/assets" -I "${RESOURCES:-$platform}" --manifest AndroidManifest.xml --java "$b/gen" \
  --min-sdk-version 29 --target-sdk-version 35 --version-name "$version" \
  --version-code "$(echo "$version" | awk -F. '{print $1 * 10000 + $2 * 100 + $3}')" "$b/res.zip"
find src "$b/gen" -name '*.java' >"$b/sources"
javac -nowarn -encoding UTF-8 --release 11 -cp "$platform" -d "$b/classes" @"$b/sources"
"$tools/d8" --release --min-api 29 --lib "$platform" --output "$b/apk" $(find "$b/classes" -name '*.class')
(cd "$b/apk" && zip -qr "$b/base.apk" .)
"$tools/zipalign" -f -P 16 4 "$b/base.apk" "$b/aligned.apk"

store=${ANYPHONE_KEYSTORE:-} pass=${ANYPHONE_KEYSTORE_PASSWORD:-throwaway}
if [ -z "$store" ]; then
  store=$b/throwaway.keystore
  keytool -genkeypair -keystore "$store" -storepass "$pass" -alias anyphone -keyalg EC \
    -dname CN=throwaway -validity 30 >/dev/null 2>&1
fi
export pass
"$tools/apksigner" sign --ks "$store" --ks-pass env:pass --out "$out" "$b/aligned.apk"
"$tools/apksigner" verify "$out"
ls -l "$out" | awk '{print "built", $NF, $5, "bytes"}'
