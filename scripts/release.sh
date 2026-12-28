#!/usr/bin/env bash
# scripts/release.sh VERSION
# Everything a release needs, in dist/release: the Mac app, the phone app, and their checksums.
# ANYPHONE_KEYSTORE and ANYPHONE_KEYSTORE_PASSWORD name the permanent phone key, ANYPHONE_IDENTITY the
# Apple certificate. ANYPHONE_TEST=1 allows a build without the permanent key, marked as a test.
set -euo pipefail
version=${1:?version, such as 0.5.2}
cd "$(dirname "$0")/.."
# The names stay the same in every release: the website and the README lead to the newest one by them.
name=AnyPhone
if [ -n "${ANYPHONE_TEST:-}" ]; then name=AnyPhone-test
elif [ -z "${ANYPHONE_KEYSTORE:-}" ]; then echo "No permanent key: set ANYPHONE_KEYSTORE. Without it, updates will not install." >&2; exit 1
fi
out=dist/release work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
rm -rf "$out" && mkdir -p "$out" "$work/disk"
env -u SDKROOT android/build.sh "$version" "$out/$name.apk"
rm -f "$out"/*.idsig
mac/build.sh "$version" "$work/disk" "$out/$name.apk"
for f in "$work/disk/AnyPhone.app/Contents/MacOS/"* "$out/$name.apk"; do
  if LC_ALL=C grep -aq "$HOME" "$f"; then echo "This computer's folders are named in $(basename "$f")" >&2; exit 1; fi
done
ln -s /Applications "$work/disk/Applications"
hdiutil create -quiet -volname AnyPhone -srcfolder "$work/disk" -format UDZO "$out/$name.dmg"
(cd "$out" && shasum -a 256 "$name".* >SHA256SUMS)
ls -l "$out" | awk 'NR > 1 {print $NF, $5}'
