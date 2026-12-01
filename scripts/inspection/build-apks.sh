#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 && ( $# != 3 || ( ${3:-} != memory && ${3:-} != gpu ) ) ]]; then
  printf 'Usage: %s <source checkout> <new output directory> [memory|gpu]\n' "$0" >&2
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
python3 "$builder_root/scripts/release-version.py" --repo "$builder_root" --ref origin/main \
  > "$output/inspection-version.json"
version=$(python3 -c 'import json, sys; v = json.load(sys.stdin); print(v["version_code"], v["version_name"])' \
  < "$output/inspection-version.json")
read -r code name <<< "$version"
fixture_sources="$output/build/fixture-sources"
mkdir -p "$fixture_sources"
if [[ ${3:-} == memory ]]; then
  mkdir "$output/build/chart-assets"
  "$JAVA_HOME/bin/java" -Djava.awt.headless=true "$inputs/memory/MakeCharts.java" "$output/build/chart-assets"
elif [[ ${3:-} != gpu ]]; then
  cp "$builder_root/app/src/androidTest/java/jp/nano/rawgallery/ForegroundPreviewChecks.java" \
     "$builder_root/app/src/sharedTest/java/jp/nano/rawgallery/ExifParityData.java" \
     "$fixture_sources/"
fi

"$source_checkout/gradlew" --project-dir "$source_checkout" \
  --project-cache-dir "$output/project-cache" --offline --no-daemon --max-workers=2 \
  --init-script "$inputs/inspection.init.gradle" \
  "-PinspectionFamily=${3:-foreground}" "-PinspectionInputs=$inputs" "-PinspectionOutput=$output/build" \
  "-PinspectionVersionCode=$code" "-PinspectionVersionName=$name" \
  :app:assembleDebug :app:assembleDebugAndroidTest

python3 "$inputs/verify-apks.py" "$sdk" "$output" "$output/inspection-version.json"
python3 "$inputs/test-manifest-verifier.py" "$output"
