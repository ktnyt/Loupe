#!/usr/bin/env bash
# Run only against a fresh AVD, with an explicit serial for all adb operations.
set -euo pipefail
cd "$(dirname "$0")/.."
segment=${1:-all}
case "$segment" in
  all|before-camera|camera-onward) ;;
  *) echo 'Choose all, before-camera or camera-onward.' >&2; exit 2 ;;
esac
sdk=${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}
image=${LOUPE_INSTRUMENTATION_IMAGE:-system-images;android-35;google_apis;x86_64}
port=${LOUPE_INSTRUMENTATION_PORT:-5580}
if [[ ! "$port" =~ ^[0-9]{4}$ ]] || (( 10#$port < 5554 || 10#$port > 5682 || 10#$port % 2 )); then
  echo 'Use an even emulator console port from 5554 through 5682.' >&2
  exit 2
fi
serial="emulator-$port"
work=$(mktemp -d)
export ANDROID_AVD_HOME="$work"
adb="$sdk/platform-tools/adb"
avd="loupe-ci-${work##*.}"
emulator_pid=
cleanup() {
  if [[ -n "$emulator_pid" ]]; then
    kill "$emulator_pid" 2>/dev/null || true
    wait "$emulator_pid" 2>/dev/null || true
  fi
  rm -rf "$work"
}
trap cleanup EXIT
mode_list=tests/ci-android-modes.txt
if [[ "$segment" != all ]]; then
  awk -v segment="$segment" '
    $1 == "camera-pilot-usb-launch" { camera_started = 1 }
    (segment == "before-camera" && !camera_started) || (segment == "camera-onward" && camera_started) { print }
    END { if (!camera_started) exit 1 }
  ' "$mode_list" > "$work/modes.txt"
  mode_list="$work/modes.txt"
fi
# Refuse to attach to a pre-existing emulator, even if it happens to use our port.
devices=$("$adb" devices)
if [[ "$devices" == *"$serial"$'\t'* ]]; then
  echo "$serial already exists; refusing to run CI checks on it." >&2
  exit 1
fi
"$sdk/cmdline-tools/latest/bin/avdmanager" create avd --name "$avd" --package "$image" --device pixel_6 < /dev/null
"$sdk/emulator/emulator" -avd "$avd" -port "$port" \
  -no-window -no-audio -no-boot-anim -no-snapshot -gpu swangle >"$work/emulator.log" 2>&1 &
emulator_pid=$!
deadline=$((SECONDS + 240))
until [[ $("$adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true) == 1 ]] &&
      "$adb" -s "$serial" shell pm path android >/dev/null 2>&1; do
  if ! kill -0 "$emulator_pid" 2>/dev/null || (( SECONDS >= deadline )); then
    cat "$work/emulator.log" >&2
    echo 'The Loupe CI emulator did not boot.' >&2
    exit 1
  fi
  sleep 2
done
running_avd=$("$adb" -s "$serial" emu avd name | tr -d '\r' | head -n 1)
if [[ "$running_avd" != "$avd" ]]; then
  echo "The selected serial does not belong to the disposable AVD ($running_avd)." >&2
  exit 1
fi
abi=$("$adb" -s "$serial" shell getprop ro.product.cpu.abilist | tr -d '\r')
case ",$abi," in
  *,arm64-v8a,*) ;;
  *) echo "The emulator cannot install the arm64-v8a Loupe APK (ABIs: $abi)." >&2; exit 1 ;;
esac
if [[ "$segment" != before-camera ]]; then
  # Only the new loop disk of this invocation's fresh emulator may be partitioned.
  hardware=$("$adb" -s "$serial" shell getprop ro.hardware | tr -d '\r')
  case "$hardware" in
    ranchu|goldfish) ;;
    *) echo 'Virtual transfer storage requires the owned emulator.' >&2; exit 1 ;;
  esac
  "$adb" -s "$serial" shell sm list-disks | tr -d '\r' | sort > "$work/disks-before.txt"
  "$adb" -s "$serial" shell sm set-virtual-disk true
  virtual_disk=
  deadline=$((SECONDS + 30))
  until [[ -n "$virtual_disk" ]]; do
    "$adb" -s "$serial" shell sm list-disks | tr -d '\r' | sort > "$work/disks-after.txt"
    virtual_disk=$(comm -13 "$work/disks-before.txt" "$work/disks-after.txt")
    if [[ -n "$virtual_disk" ]]; then break; fi
    if (( SECONDS >= deadline )); then
      echo 'The owned virtual disk did not appear.' >&2; exit 1
    fi
    sleep 1
  done
  if [[ ! "$virtual_disk" =~ ^disk:7,[0-9]+$ ]]; then
    echo 'Refusing to partition anything except one newly created emulator loop disk.' >&2; exit 1
  fi
  "$adb" -s "$serial" shell sm partition "$virtual_disk" public
  virtual_volume="public:7,$(( ${virtual_disk##*,} + 1 ))"
  deadline=$((SECONDS + 30))
  until "$adb" -s "$serial" shell sm list-volumes public | tr -d '\r' |
      awk -v expected="$virtual_volume" '$1 == expected && $2 == "mounted" && $3 != "null" {ok=1} END {exit !ok}'; do
    if (( SECONDS >= deadline )); then
      echo 'The owned virtual destination did not mount.' >&2; exit 1
    fi
    sleep 1
  done
fi
"$adb" -s "$serial" shell svc power stayon true
"$adb" -s "$serial" shell wm dismiss-keyguard
"$adb" -s "$serial" install -g app/build/outputs/apk/debug/app-debug.apk
"$adb" -s "$serial" install -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk

staged_exit_reason() {
  local since=$1 result=$2 pid reason
  pid=$(LC_ALL=C awk '
    /^INSTRUMENTATION_STATUS: loupeStagedTransferUiPid=/ {
      count++
      if ($0 ~ /^INSTRUMENTATION_STATUS: loupeStagedTransferUiPid=[1-9][0-9]{0,6}$/) {
        sub(/^.*=/, "")
        pid = $0
      }
    }
    END { if (count == 1 && pid != "") print pid }
  ' <<< "$result")
  if [[ -n "$since" && -n "$pid" ]]; then
    reason=$("$adb" -s "$serial" shell dumpsys activity exit-info jp.nano.rawgallery 2>/dev/null |
      LC_ALL=C awk -v since="$since" -v wanted="$pid" '
        /^[[:blank:]]*ApplicationExitInfo #[0-9]+:/ { stamp = pid = ""; next }
        /^[[:blank:]]*timestamp=/ {
          stamp = substr($0, index($0, "timestamp=") + 10, 23)
          pid = ""
          if (match($0, /[[:blank:]]pid=[1-9][0-9]*[[:blank:]]/))
            pid = substr($0, RSTART + 5, RLENGTH - 6)
          next
        }
        /^[[:blank:]]*process=jp[.]nano[.]rawgallery[[:blank:]]+reason=[0-9][0-9]?[[:blank:]]/ {
          if (pid == wanted && stamp >= since && stamp > latest &&
              stamp ~ /^[0-9-]+ [0-9:.]+$/ && length(stamp) == 23) {
            match($0, /reason=[0-9]+/)
            reason = substr($0, RSTART + 7, RLENGTH - 7)
            latest = stamp
          }
        }
        END { if (latest != "") print reason }
      ') || reason=
  fi
  printf 'staged_transfer_exit reason=%s\n' "${reason:-unavailable}"
}

run_instrumentation() {
  local label=$1 result status=0 expected exact=0 stderr_file="$work/instrumentation.stderr"
  shift
  printf '\nRunning Android instrumentation: %s\n' "$label"
  local started=
  case "$label" in
    camera-pilot-staged-transfer-ui|camera-pilot-staged-transfer-ui\ \(*\))
      started=$("$adb" -s "$serial" shell "date '+%Y-%m-%d %H:%M:%S.%N'" 2>/dev/null) || started=
      started=${started%$'\r'}
      if [[ "$started" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}\ [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{9}$ ]]; then
        started=${started:0:23}
      else
        started=
      fi ;;
  esac
  result=$("$adb" -s "$serial" shell am instrument -w -r "$@" < /dev/null 2>"$stderr_file") || status=$?
  printf '%s\n' "$result"
  if [[ -s "$stderr_file" ]]; then cat "$stderr_file" >&2; fi
  if (( status != 0 )); then
    printf 'Instrumentation adb status: %s\n' "$status" >&2
  fi
  case "$label" in
    camera-history-migration) expected='INSTRUMENTATION_RESULT: stream=PASS CameraSync history migration'; exact=1 ;;
    confidence-store) expected='INSTRUMENTATION_RESULT: stream=PASS confidence SQLite:' ;;
    camera-ledger) expected='INSTRUMENTATION_RESULT: stream=PASS camera ledger:' ;;
    camera-ledger-teardown) expected='INSTRUMENTATION_RESULT: stream=PASS camera ledger teardown:' ;;
    foreground-preview-lanes|foreground-preview-lanes\ \(expectedSerial=*\)) expected='INSTRUMENTATION_RESULT: stream=PASS foreground preview:' ;;
    *) expected='INSTRUMENTATION_RESULT: stream=PASS ' ;;
  esac
  if (( status != 0 )) || ! awk -v expected="$expected" -v exact="$exact" '
    { if (finished && $0 !~ /^[[:space:]]*$/) bad = 1 }
    /^INSTRUMENTATION_CODE:/ {
      codes++; if (streams != 1 || $0 != "INSTRUMENTATION_CODE: -1") bad = 1
      finished = 1
    }
    /^INSTRUMENTATION_RESULT: stream=/ {
      streams++; if (codes || index($0, expected) != 1 || (exact && $0 != expected)) bad = 1
    }
    /^INSTRUMENTATION_(FAILED|ABORTED):/ { bad = 1 }
    /^INSTRUMENTATION_STATUS_CODE:[[:blank:]]*-[0-9]+[[:space:]]*$/ { bad = 1 }
    /^INSTRUMENTATION_STATUS:[[:blank:]]*Error=/ { bad = 1 }
    /^INSTRUMENTATION_RESULT: (shortMsg|longMsg)=/ { bad = 1 }
    END { exit !(codes == 1 && streams == 1 && !bad) }
  ' <<< "$result"; then
    if [[ "$label" == photo-edit ]]; then
      "$adb" -s "$serial" logcat -d -s LoupeRawEdit:I '*:S' |
        awk '/full[.]prepare|fixture[.]cancel|jpeg[.]load[.]complete/ {print}' || true
    elif [[ "$label" == nano-background ]]; then
      "$adb" -s "$serial" logcat -d -s LoupeNanoFixture:E '*:S' || true
    elif [[ "$label" == visual-status ]]; then
      "$adb" -s "$serial" logcat -d -s LoupeVisualSwipe:I '*:S' || true
    elif [[ "$label" == look-removal ]]; then
      "$adb" -s "$serial" logcat -d -s LoupeLookFixture:I '*:S' || true
    elif [[ "$label" == viewer-screen ]]; then
      "$adb" -s "$serial" logcat -d -s LoupeViewerTap:I '*:S' || true
    elif [[ "$label" == camera-pilot-staged-transfer-ui || "$label" == camera-pilot-staged-transfer-ui\ \(*\) ]] &&
        grep -Fxq 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.' <<< "$result"; then
      staged_exit_reason "$started" "$result"
    elif [[ "$label" == tag-confidence ||
            "$label" == 'tag-confidence (confidence_rebuild_delay_ms=12000)' ]]; then
      "$adb" -s "$serial" logcat -d -s LoupeConfidenceGate:I '*:S' || true
    fi
    if (( status != 0 )); then exit "$status"; fi
    echo "$label did not report PASS." >&2
    exit 1
  fi
}

# Modes are ordered because seed/verify pairs must share the same disposable device.
ran=false
while read -r mode key value; do
  case "$mode" in ''|\#*) continue ;; esac
  ran=true
  args=(-e width 400 -e font 1.0)
  if [[ -n "$key" ]]; then
    args+=(-e "$key" "$value")
  fi
  run_instrumentation "$mode${key:+ ($key=$value)}" -e mode "$mode" \
    "${args[@]}" jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation
done < "$mode_list"
if ! "$ran"; then
  echo 'No Android instrumentation modes were configured.' >&2
  exit 1
fi

if [[ "$segment" != before-camera ]]; then
  "$adb" -s "$serial" install -g raw-experiment/build/outputs/apk/debug/raw-experiment-debug.apk
  "$adb" -s "$serial" install -g raw-experiment/build/outputs/apk/androidTest/debug/raw-experiment-debug-androidTest.apk
  run_instrumentation 'raw-edit-full' -e full true \
    jp.nano.rawgallery.rawexperiment.test/jp.nano.rawgallery.RawEditInstrumentation
fi
