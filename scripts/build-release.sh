#!/usr/bin/env bash
# Builds a signed release APK for N.list.
#
# Needs: JDK 17, Android SDK with platform 34 + build-tools 34.0.0, Gradle 8.9.
# The signing key is never in this repo. Point the build at it with env vars:
#
#   NLIST_KEYSTORE           path to nlist-release.keystore
#   NLIST_KEYSTORE_PASSWORD  keystore password
#   NLIST_KEY_PASSWORD       key password (same value as the keystore password)
#   NLIST_KEY_ALIAS          key alias (defaults to "nlist")
#
# Or put the same four keys in local.properties at the repo root, as
# nlist.keystore / nlist.keystore.password / nlist.key.alias / nlist.key.password.
# local.properties is gitignored and must never be committed.
#
# Usage: ./scripts/build-release.sh
set -euo pipefail

cd "$(dirname "$0")/.."

: "${NLIST_KEYSTORE:?set NLIST_KEYSTORE to the path of nlist-release.keystore}"
: "${NLIST_KEYSTORE_PASSWORD:?set NLIST_KEYSTORE_PASSWORD}"
: "${NLIST_KEY_PASSWORD:?set NLIST_KEY_PASSWORD}"
export NLIST_KEY_ALIAS="${NLIST_KEY_ALIAS:-nlist}"

[ -f "$NLIST_KEYSTORE" ] || { echo "keystore not found: $NLIST_KEYSTORE" >&2; exit 1; }
[ -n "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" ] || { echo "set ANDROID_HOME to your Android SDK" >&2; exit 1; }

GRADLE="${GRADLE:-gradle}"
command -v "$GRADLE" >/dev/null || { echo "gradle not found (set GRADLE=/path/to/gradle)" >&2; exit 1; }

"$GRADLE" assembleRelease --no-daemon

APK=app/build/outputs/apk/release/app-release.apk
[ -f "$APK" ] || { echo "build produced no APK" >&2; exit 1; }

SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
APKSIGNER="$SDK/build-tools/34.0.0/apksigner"
if [ -x "$APKSIGNER" ]; then
  "$APKSIGNER" verify --print-certs "$APK" | grep -E "certificate DN|SHA-256 digest"
else
  echo "apksigner not found; skipping signature check"
fi

echo
echo "APK: $APK"
sha256sum "$APK" 2>/dev/null || shasum -a 256 "$APK"
echo
echo "versionCode / versionName:"
"$SDK/build-tools/34.0.0/aapt" dump badging "$APK" 2>/dev/null | head -1 || true
