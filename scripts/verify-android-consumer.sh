#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
"$root/gradlew" "$@" :verify:publishReleasePublicationToBundleRepository
mkdir -p "$work/vendor"
cp -R "$root/verify/build/repository" "$work/vendor/koreaaitel-maven"
cp "$root/verification/consumer/settings.gradle.kts" "$work/"
cp "$root/gradle.properties" "$work/"
cp -R "$root/verify-sample/src" "$work/"
sed -e 's/id("com.android.application")/id("com.android.application") version "9.5.0"/' \
    -e 's/id("org.jetbrains.kotlin.plugin.compose")/id("org.jetbrains.kotlin.plugin.compose") version "2.4.21"/' \
    -e 's/project(":verify")/"com.koreaaitel:verify:1.0.0-preview.1"/' \
    "$root/verify-sample/build.gradle.kts" > "$work/build.gradle.kts"
"$root/gradlew" -p "$work" "$@" assembleDebug
