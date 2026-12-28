#!/usr/bin/env bash
# mac/build.sh VERSION OUTPUT_FOLDER [PHONE_APP.apk]
# Builds AnyPhone.app for Apple silicon and Intel; ANYPHONE_ARCHS=arm64 for one of them only. Run on a Mac with Xcode and Rust.
# Signing: ANYPHONE_IDENTITY names a "Developer ID Application" certificate. Without it the app is
# signed for this machine only, and other Macs ask before opening it.
set -euo pipefail
version=${1:?version} out=$(mkdir -p "${2:?output}" && cd "$2" && pwd) apk=${3:-}
[ -z "$apk" ] || apk=$(cd "$(dirname "$apk")" && pwd)/$(basename "$apk")
cd "$(dirname "$0")"
app=$out/AnyPhone.app
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
export MACOSX_DEPLOYMENT_TARGET=14.0
# This computer's folders do not belong in what others download.
export RUSTFLAGS="--remap-path-prefix=$HOME=/build" CFLAGS="-ffile-prefix-map=$HOME=/build"
archs=${ANYPHONE_ARCHS:-arm64 x86_64} engines=() apps=()
for arch in $archs; do
  t=${arch/arm64/aarch64}-apple-darwin
  rustup target add "$t" >/dev/null 2>&1
  cargo build --release -p anyphone --target "$t"
  engines+=("../target/$t/release/anyphone") apps+=("$out/AnyPhone-$arch")
done
lipo -create -output "$app/Contents/MacOS/anyphone-engine" "${engines[@]}"
for arch in $archs; do
  swiftc -O -whole-module-optimization -swift-version 5 -parse-as-library -file-prefix-map "$HOME=/build" ${SELFTEST:+-D SELFTEST} \
    -target "$arch-apple-macos14.0" -o "$out/AnyPhone-$arch" Sources/AnyPhone/*.swift
done
lipo -create -output "$app/Contents/MacOS/AnyPhone" "${apps[@]}"
rm "${apps[@]}"
strip -S -x "$app/Contents/MacOS/AnyPhone" "$app/Contents/MacOS/anyphone-engine"
sed "s/VERSION/$version/" Info.plist >"$app/Contents/Info.plist"
swift icon.swift "$out/AnyPhone.iconset" && iconutil -c icns -o "$app/Contents/Resources/AnyPhone.icns" "$out/AnyPhone.iconset"
rm -r "$out/AnyPhone.iconset"
[ -z "$apk" ] || cp "$apk" "$app/Contents/Resources/AnyPhone.apk"
cp ../LICENSE ../NOTICE ../THIRD_PARTY_NOTICES.md "$app/Contents/Resources/"
mkdir "$app/Contents/Resources/Fonts" && cp ../design/fonts/* "$app/Contents/Resources/Fonts/"
identity=${ANYPHONE_IDENTITY:--}
[ "$identity" = - ] && options=() || options=(--options runtime --timestamp)
codesign --force --sign "$identity" ${options[@]+"${options[@]}"} "$app/Contents/MacOS/anyphone-engine"
# Without a certificate macOS knows an app by the hash of its code, and asks for the microphone again
# after every update. Naming the app instead keeps the answer.
[ "$identity" = - ] && options=(--requirements '=designated => identifier "app.anyphone.mac"')
codesign --force --sign "$identity" ${options[@]+"${options[@]}"} --entitlements AnyPhone.entitlements "$app"
codesign --verify --deep --strict "$app"
du -sh "$app"
