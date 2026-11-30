#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 ]]; then
  printf 'Usage: %s <source checkout> <new output directory>\n' "$0" >&2
  exit 2
fi
inputs=$(cd "$(dirname "$0")" && pwd -P)
source_checkout=$(cd "$1" && pwd -P)
# Require a fresh destination so a failed check cannot leave a previous passed APK in its place.
mkdir "$2"
output=$(cd "$2" && pwd -P)
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME or ANDROID_SDK_ROOT}}
# Use only the existing local debug signer. Publication credentials are outside this build.
unset LOUPE_SIGNING_KEYSTORE LOUPE_RELEASE_KEYSTORE LOUPE_RELEASE_STORE_PASSWORD
unset LOUPE_RELEASE_KEY_ALIAS LOUPE_RELEASE_KEY_PASSWORD

# Run the filesystem guards on the host without adding their classes to either APK.
host_classes="$output/host-classes"
mkdir "$host_classes"
"${JAVA_HOME:?Set JAVA_HOME to JDK 17}/bin/javac" -d "$host_classes" \
  "$inputs/instrumentation/java/jp/nano/rawgallery/inspection/SyntheticHandoffChecks.java" \
  "$inputs/SyntheticHandoffHostChecks.java"
"$JAVA_HOME/bin/java" -cp "$host_classes" jp.nano.rawgallery.inspection.SyntheticHandoffHostChecks

# Stage only the shared test sources by name, even when building another checkout.
builder_root=$(cd "$inputs/../.." && pwd -P)
fixture_sources="$output/build/fixture-sources"
mkdir -p "$fixture_sources"
cp "$builder_root/app/src/androidTest/java/jp/nano/rawgallery/ForegroundPreviewChecks.java" \
   "$builder_root/app/src/sharedTest/java/jp/nano/rawgallery/ExifParityData.java" \
   "$fixture_sources/"

"$source_checkout/gradlew" --project-dir "$source_checkout" \
  --project-cache-dir "$output/project-cache" --offline --no-daemon --max-workers=2 \
  --init-script "$inputs/inspection.init.gradle" \
  "-PinspectionInputs=$inputs" "-PinspectionOutput=$output/build" \
  :app:assembleDebug :app:assembleDebugAndroidTest

python3 "$inputs/verify-apks.py" "$sdk" "$output"
python3 "$inputs/test-manifest-verifier.py" "$output"
