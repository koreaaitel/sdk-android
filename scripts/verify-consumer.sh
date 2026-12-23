#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
archive="$root/build/distributions/KoreaAITel-android-maven-0.2.0.zip"
cp -R "$root/verification/consumer" "$work/app"
unzip -q "$archive" -d "$work/app/vendor"
"$root/gradlew" -p "$work/app" "$@" assembleDebug assembleRelease testDebugUnitTest
unzip -Z1 "$work"/app/build/outputs/apk/debug/*.apk | grep 'lib/arm64-v8a/libjingle_peerconnection_so.so'
