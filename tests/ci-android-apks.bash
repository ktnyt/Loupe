#!/usr/bin/env bash
# Called only by Actions after the disposable emulator is ready.
set -euo pipefail
destination=$1
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
stage=$2
case "$stage" in
  debug) files=(app/build/outputs/apk/debug/app-debug.apk
                app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk) ;;
  extra) files=(raw-experiment/build/outputs/apk/debug/raw-experiment-debug.apk
                raw-experiment/build/outputs/apk/androidTest/debug/raw-experiment-debug-androidTest.apk
                app/build/outputs/apk/release/app-release.apk) ;;
  *) exit 2 ;;
esac
# On shard-only retries GitHub also renumbers copied, previously successful jobs.
# The actual upload step retains the original attempt in its recorded name.
deadline=$((SECONDS + 900))
errors=$(mktemp)
trap 'rm -f "$errors"' EXIT
retries=0
while :; do
  if ! result=$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/jobs?filter=latest" \
    --jq '.jobs[] | select(.name == "verify-build / build") |
          ([.steps[]? | select(.name | startswith("Upload debug APKs attempt "))] | first) as $upload |
          [($upload.name // "pending" | split(" ") | last), (.conclusion // .status),
           ($upload.conclusion // "waiting")] | @tsv' 2>"$errors"); then
    cat "$errors" >&2
    if grep -Eq '^gh: .*[(]HTTP 50[0234][)]$' "$errors" && (( retries < 3 && SECONDS < deadline )); then
      retries=$((retries + 1))
      echo "GitHub server error reading build status, retry $retries/3" >&2
      sleep $((5 * retries))
      continue
    fi
    echo 'Failed to read verification build status.' >&2
    exit 1
  fi
  read -r attempt status debug <<< "$result"
  case "$status" in
    success) [[ "$debug" == success ]] || exit 1; break ;;
    in_progress) if [[ "$stage" == debug && "$debug" == success ]]; then break; fi ;;
    queued|waiting|pending|requested|'') ;;
    *) echo "Verification build did not succeed: $status" >&2; exit 1 ;;
  esac
  if (( SECONDS >= deadline )); then
    echo 'Timed out waiting for the verification build.' >&2
    exit 1
  fi
  sleep 5
done
[[ "$attempt" =~ ^[1-9][0-9]*$ ]]
if [[ "$stage" == extra ]]; then
  test "$(cat "$destination/debug/attempt")" = "$attempt"
fi
gh run download "$GITHUB_RUN_ID" --repo "$GITHUB_REPOSITORY" \
  --name "loupe-$stage-$GITHUB_RUN_ID-$attempt" --dir "$destination/$stage"
cd "$destination/$stage"
test "$(cat verification-source.sha)" = "$GITHUB_SHA"
sha256sum "${files[@]}" > actual.sha256
cmp verification-apks.sha256 actual.sha256
echo "$attempt" > attempt
