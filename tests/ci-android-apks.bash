#!/usr/bin/env bash
# Called only by Actions after the disposable emulator is ready.
set -euo pipefail
destination=$1
test "$(git rev-parse HEAD)" = "$GITHUB_SHA"
# Wait for the producer, not merely a matching artifact from an earlier attempt.
deadline=$((SECONDS + 900))
while :; do
  result=$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID/jobs?filter=latest" \
    --jq '.jobs[] | select(.name == "verify-build / build") | (.conclusion // .status)')
  case "$result" in
    success) break ;;
    queued|in_progress|waiting|pending|requested|'') ;;
    *) echo "Verification build did not succeed: $result" >&2; exit 1 ;;
  esac
  if (( SECONDS >= deadline )); then
    echo 'Timed out waiting for the verification build.' >&2
    exit 1
  fi
  sleep 5
done
gh run download "$GITHUB_RUN_ID" --repo "$GITHUB_REPOSITORY" \
  --name "loupe-full-$GITHUB_RUN_ID" --dir "$destination"
cd "$destination"
test "$(cat verification-source.sha)" = "$GITHUB_SHA"
sha256sum \
  app/build/outputs/apk/debug/app-debug.apk \
  app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk \
  raw-experiment/build/outputs/apk/debug/raw-experiment-debug.apk \
  raw-experiment/build/outputs/apk/androidTest/debug/raw-experiment-debug-androidTest.apk \
  app/build/outputs/apk/release/app-release.apk > actual.sha256
cmp verification-apks.sha256 actual.sha256
