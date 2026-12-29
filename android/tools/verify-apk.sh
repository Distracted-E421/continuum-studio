#!/usr/bin/env bash
# verify-apk.sh -- confirm a built APK carries the expected package id and version.
#
# `unzip -p ... AndroidManifest.xml` gives binary XML and `strings` on it is unreliable, so the
# check goes through the dex: the package name appears as a type descriptor (slashes) in every
# class reference. Also reports the version from output-metadata.json, which is authoritative
# (the repo notes: never read the version from a build log).
#
# usage: tools/verify-apk.sh [APK] [EXPECTED_ID] [EXPECTED_VERSION]
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

APK="${1:-app/build/outputs/apk/debug/app-debug.apk}"
WANT_ID="${2:-dev.continuumlogic.continuumstudio}"
WANT_VER="${3:-1.20.0}"
WANT_DESC="${WANT_ID//.//}"

[ -f "$APK" ] || { echo "FAIL: no APK at $APK" >&2; exit 1; }

fail=0
say() { printf '%-6s %s\n' "$1" "$2"; }

# --- version, from metadata (not the log) ---------------------------------------------------
meta="$(dirname "$APK")/output-metadata.json"
if [ -f "$meta" ]; then
  got_ver="$(jq -r '.elements[0].versionName' "$meta" 2>/dev/null)"
  got_code="$(jq -r '.elements[0].versionCode' "$meta" 2>/dev/null)"
  if [ "$got_ver" = "$WANT_VER" ]; then say PASS "versionName $got_ver"
  else say FAIL "versionName $got_ver (want $WANT_VER)"; fail=1; fi
  # major*10000 + minor*100 + patch
  want_code=$(( ${WANT_VER%%.*} * 10000 + $(echo "$WANT_VER" | cut -d. -f2) * 100 + $(echo "$WANT_VER" | cut -d. -f3) ))
  if [ "$got_code" = "$want_code" ]; then say PASS "versionCode $got_code"
  else say FAIL "versionCode $got_code (want $want_code)"; fail=1; fi
else
  say FAIL "no output-metadata.json next to the APK"; fail=1
fi

# --- package id, across every dex -----------------------------------------------------------
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
unzip -q -o "$APK" 'classes*.dex' -d "$tmp" 2>/dev/null || true
mapfile -t dexes < <(find "$tmp" -name '*.dex')

new=0; old=0
for d in "${dexes[@]}"; do
  n="$(strings "$d" | grep -c "$WANT_DESC" || true)"
  o="$(strings "$d" | grep -c 'com/example/continuumstudio' || true)"
  new=$((new + n)); old=$((old + o))
done

if [ "$new" -gt 0 ]; then say PASS "new package id present ($new refs across ${#dexes[@]} dex files)"
else say FAIL "new package id NOT found in any dex"; fail=1; fi

if [ "$old" -gt 0 ]; then say FAIL "old com/example/continuumstudio still present ($old refs)"; fail=1
else say PASS "old package id absent"; fi

echo
[ "$fail" -eq 0 ] && echo "APK OK" || echo "APK HAS PROBLEMS"
exit "$fail"
