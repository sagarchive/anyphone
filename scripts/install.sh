#!/usr/bin/env bash
# scripts/install.sh [PHONE_APP.apk]
# On a Mac: builds AnyPhone for it, puts it into Applications, and installs the phone app on the phone
# connected by cable. Without an argument it takes dist/AnyPhone.apk.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p dist
apk=${1:-dist/AnyPhone.apk}
[ -f "$apk" ] || { echo "No phone app at $apk: android/build.sh 0.5.4 dist/AnyPhone.apk" >&2; exit 1; }
ANYPHONE_ARCHS=$(uname -m) mac/build.sh 0.5.4 dist "$apk"
osascript -e 'tell application "AnyPhone" to quit' >/dev/null 2>&1 || true
rm -rf /Applications/AnyPhone.app
cp -R dist/AnyPhone.app /Applications/
echo "Mac app: in Applications"
command -v adb >/dev/null || { echo "No adb: brew install android-platform-tools, or scan the code on the Mac with the phone"; exit 1; }
adb -d get-state >/dev/null || { echo "No phone: connect it, turn on USB debugging, and allow this Mac on the phone"; exit 1; }
# Another key means another app to Android: then only removing the old one helps, and with it its pairing.
adb -d install -r "$apk" || { adb -d uninstall app.anyphone >/dev/null || true; adb -d install "$apk"; }
adb -d shell am start -n app.anyphone/.MainActivity >/dev/null
open -a /Applications/AnyPhone.app
echo "Both are open. In the Mac app choose Add Phone and scan the code."
