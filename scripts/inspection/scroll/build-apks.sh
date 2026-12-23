#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 ]]; then
  printf 'Usage: %s <clean pinned-source checkout> <new output directory>\n' "$0" >&2
  exit 2
fi
profile=$(cd "$(dirname "$0")" && pwd -P)
checkout=$(cd "$1" && pwd -P)
source=7cc3868a14fe966469dcf1413b12d2046eabb8c0
tree=28064d50690f30d568d1879069657f8480485646
[[ "$(git -C "$checkout" rev-parse HEAD)" == "$source" ]]
[[ "$(git -C "$checkout" rev-parse 'HEAD^{tree}')" == "$tree" ]]
python3 -I "$profile/profile-source.py" check-product-index "$checkout"
[[ -z "$(git -C "$checkout" status --porcelain --untracked-files=all)" ]]
[[ -z "$(git -C "$checkout" status --short --ignored -- app/src)" ]]
umask 077
mkdir "$2"
output=$(cd "$2" && pwd -P)
profile_tree=$(python3 -I "$profile/profile-source.py" capture "$profile" "$output/profile")
snapshot="$output/profile"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME or ANDROID_SDK_ROOT}}
unset LOUPE_SIGNING_KEYSTORE LOUPE_RELEASE_KEYSTORE LOUPE_RELEASE_STORE_PASSWORD
unset LOUPE_RELEASE_KEY_ALIAS LOUPE_RELEASE_KEY_PASSWORD

mkdir -p "$output/identity/app" "$output/identity/test"
for role in app test; do
  printf '{"profile":"owned-scroll-preflight","profile_tree":"%s","source":"%s","tree":"%s","role":"%s"}\n' \
    "$profile_tree" "$source" "$tree" "$role" > "$output/identity/$role/scroll-preflight-source.json"
done

"$checkout/gradlew" --project-dir "$checkout" \
  --project-cache-dir "$output/project-cache" --offline --no-daemon --max-workers=2 \
  --init-script "$snapshot/scroll.init.gradle" \
  "-PscrollInputs=$snapshot" "-PscrollOutput=$output" \
  :app:assembleDebug :app:assembleDebugAndroidTest

[[ "$(git -C "$checkout" rev-parse HEAD)" == "$source" ]]
python3 -I "$snapshot/profile-source.py" check-product-index "$checkout"
[[ -z "$(git -C "$checkout" status --porcelain --untracked-files=all)" ]]
[[ -z "$(git -C "$checkout" status --short --ignored -- app/src)" ]]
python3 -I "$snapshot/profile-source.py" verify "$profile" "$profile_tree"
python3 -I "$snapshot/verify-apks.py" "$sdk" "$output" "$profile_tree"
