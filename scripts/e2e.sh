#!/usr/bin/env bash
# scripts/e2e.sh [MAC_COMMAND] [PHONE_COMMAND]
# Two real processes: pair, send, kill the receiver halfway, resume, compare.
set -euo pipefail
cd "$(dirname "$0")/.."
bin="$PWD/target/release/anyphone"
mac=${1:-$bin} phone=${2:-$bin} port=47811
t=$(mktemp -d); pids=()
trap 'kill "${pids[@]}" 2>/dev/null || true; rm -rf "$t"' EXIT
mkdir "$t/inbox"; cd "$t"
on_mac() { ANYPHONE_HOME=$t/mac ANYPHONE_NAME=Mac exec $mac "$@"; }
on_phone() { ANYPHONE_HOME=$t/phone ANYPHONE_NAME=Phone $phone "$@"; }
fail() { echo "FAILED: $1"; cat "$t"/*.log; exit 1; }

on_mac pair --dir inbox --addr 127.0.0.1 --port $port >mac.log 2>&1 & pids+=($!)
for _ in $(seq 50); do grep -q ANYPHONE1 mac.log && break; sleep 0.1; done
code=$(grep -o 'ANYPHONE1:[A-Z0-9]*' mac.log)
on_phone join "$code" | grep -q "paired with Mac" || fail "pairing"
if on_phone join "$code" 2>/dev/null; then fail "a used code was accepted"; fi

head -c "${BYTES:-400000000}" /dev/urandom >movie.mov; : >empty.txt; echo hi >"ફોટો 1.txt"
on_phone send empty.txt "ફોટો 1.txt" >/dev/null || fail "small files"
cmp "ફોટો 1.txt" "inbox/ફોટો 1.txt" && [ -e inbox/empty.txt ] || fail "small files differ"

on_phone send movie.mov >send.log 2>&1 & sender=$!
for _ in $(seq 400); do
  part=$(find inbox -name '.*.part' -size +20M) && [ -n "$part" ] && break; sleep 0.02
done
kill -9 "${pids[0]}"; wait "${pids[0]}" 2>/dev/null || true
before=$(cat inbox/.*.part | wc -c) || fail "the copy finished before it could be interrupted"
on_mac listen --dir inbox --port $port >mac2.log 2>&1 & pids+=($!)
wait $sender || fail "sender gave up"
cmp movie.mov inbox/movie.mov || fail "files differ"
on_phone say "નમસ્તે"; sleep 0.2; grep -q "text: નમસ્તે" mac2.log || fail "text"
echo "ok: killed after $((before / 1000000)) MB, resumed, identical"
