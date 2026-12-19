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
# A retry of only a failed shard can reuse a successful producer from a prior attempt.
deadline=$((SECONDS + 900))
while :; do
  result=$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/jobs?filter=latest" \
    --jq '.jobs[] | select(.name == "verify-build / build") |
          [.run_attempt, (.conclusion // .status),
           ([.steps[]? | select(.name == "Upload debug APKs") | .conclusion] | first // "waiting")] | @tsv')
  read -r attempt status debug <<< "$result"
  case "$status" in
    success) break ;;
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
