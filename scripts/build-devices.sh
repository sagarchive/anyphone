#!/usr/bin/env bash
# scripts/build-devices.sh
# Builds the command-line tool for Macs and for Android phones (arm64) from a Linux machine.
# On a Mac, `cargo build --release` is all you need.
# Needs: pip install ziglang cargo-zigbuild, and the Rust library source
# (rustup component add rust-src).
set -euo pipefail
cd "$(dirname "$0")/.."
export RUSTC_BOOTSTRAP=1 MACOSX_DEPLOYMENT_TARGET=13.0
export CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_RUSTFLAGS="-C link-self-contained=no -C target-feature=+crt-static"
mkdir -p dist
build() {
  cargo zigbuild --release -p anyphone "${@:3}" --target "$1" -Zbuild-std=std,panic_abort
  cp "target/$1/release/anyphone" "dist/$2"
}
build aarch64-apple-darwin anyphone-mac-apple-silicon
build x86_64-apple-darwin anyphone-mac-intel
build aarch64-unknown-linux-musl anyphone-android-arm64
(cd dist && sha256sum anyphone-* > SHA256SUMS)
