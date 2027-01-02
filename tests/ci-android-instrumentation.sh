#!/usr/bin/env bash
# Run only against a fresh AVD, with an explicit serial for all adb operations.
set -euo pipefail
cd "$(dirname "$0")/.."
# Keep the read-only artifact token out of emulator and adb environments.
apk_token=${LOUPE_APK_TOKEN:-}
unset LOUPE_APK_TOKEN
segment=${1:-all}
case "$segment" in
  all|before-camera|camera-onward|ranking|sharing|camera|settings|move) ;;
  *) echo 'Unknown Android instrumentation segment.' >&2; exit 2 ;;
esac
sdk=${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}
image=${LOUPE_INSTRUMENTATION_IMAGE:-system-images;android-35;google_apis;x86_64}
port=${LOUPE_INSTRUMENTATION_PORT:-5580}
if [[ ! "$port" =~ ^[0-9]{4}$ ]] || (( 10#$port < 5554 || 10#$port > 5682 || 10#$port % 2 )); then
  echo 'Use an even emulator console port from 5554 through 5682.' >&2
  exit 2
fi
serial="emulator-$port"

# These are cumulative host counters for timing and correlation across boundaries.
# Emulator CPU usage and host CPU pressure do not identify the cause of a stall.
observation_proc=/proc
observation_uint='^(0|[1-9][0-9]{0,17})$'
observation_started_uptime=
observation_starttime=
observation_emulator_exe=
observation_previous_uptime=0
observation_previous_ticks=0
observation_previous_pressure=0

observation_read_uptime() {
  local raw
  observation_uptime=unavailable
  if { IFS=' ' read -r raw _ < "$observation_proc/uptime"; } 2>/dev/null &&
      [[ "$raw" =~ ^(0|[1-9][0-9]{0,14})\.([0-9]{2})$ ]]; then
    observation_uptime=$(( 100 * BASH_REMATCH[1] + 10#${BASH_REMATCH[2]} ))
  fi
}

observation_read_emulator_stat() {
  local stat=
  local -a fields
  # comm can contain spaces, newlines and parentheses. The numeric fields follow
  # its final ") ". The array starts with stat field 3 (state).
  IFS= read -r -d '' stat < "$observation_proc/$emulator_pid/stat" || :
  [[ "$stat" == "$emulator_pid ("*") "* ]] || return 1
  IFS=' ' read -r -a fields <<< "${stat##*) }" || return 1
  [[ "${fields[0]:-}" =~ ^[A-Za-z]$ &&
     "${fields[11]:-}" =~ $observation_uint &&
     "${fields[12]:-}" =~ $observation_uint &&
     "${fields[19]:-}" =~ $observation_uint ]] || return 1
  observation_stat_starttime=${fields[19]}
  observation_stat_ticks=$(( fields[11] + fields[12] ))
}

observation_confirm_emulator() {
  local path
  [[ -n "$observation_starttime" ]] || return 0
  # The launcher can exec QEMU while booting. Pin the executable only after
  # adb has verified the booted AVD, and keep the pre-exec stat starttime.
  for path in "$sdk/emulator/emulator" "$sdk"/emulator/qemu/linux-*/qemu-system-*; do
    if [[ -x "$path" && "$observation_proc/$emulator_pid/exe" -ef "$path" ]]; then
      observation_emulator_exe=$path
      break
    fi
  done
}

observation_read_pressure() {
  local category avg10 avg60 avg300 total extra
  observation_pressure=unavailable
  while IFS=' ' read -r category avg10 avg60 avg300 total extra; do
    [[ "$category" == some ]] || continue
    if [[ "$avg10" =~ ^avg10=[0-9]+\.[0-9]{2}$ &&
          "$avg60" =~ ^avg60=[0-9]+\.[0-9]{2}$ &&
          "$avg300" =~ ^avg300=[0-9]+\.[0-9]{2}$ &&
          "$total" == total=* && -z "$extra" && "${total#total=}" =~ $observation_uint ]]; then
      observation_pressure=${total#total=}
    fi
    break
  done < "$observation_proc/pressure/cpu"
}

observation_check_counter() {
  local metric=$1 previous=$2 current=${!1} last=${!2}
  # Retain the last valid value over a missing sample. After a reset, the
  # counter is incomparable with earlier observations for the rest of the run.
  [[ "$current" != unavailable ]] || return 0
  if [[ "$last" == unavailable ]] || (( current < last )); then
    printf -v "$metric" '%s' unavailable
    printf -v "$previous" '%s' unavailable
  else
    printf -v "$previous" '%s' "$current"
  fi
}

observation_boundary() {
  local event=$1 mode=${2:-} key=${3:-} value=${4:-}
  local ticks=unavailable cpus clock_ticks
  observation_read_uptime
  observation_read_pressure 2>/dev/null || observation_pressure=unavailable
  if [[ -n "$observation_emulator_exe" &&
        "$observation_proc/$emulator_pid/exe" -ef "$observation_emulator_exe" ]] &&
      observation_read_emulator_stat 2>/dev/null &&
      [[ "$observation_stat_starttime" == "$observation_starttime" &&
        "$observation_proc/$emulator_pid/exe" -ef "$observation_emulator_exe" ]]; then
    ticks=$observation_stat_ticks
  fi
  observation_check_counter observation_uptime observation_previous_uptime
  observation_check_counter ticks observation_previous_ticks
  observation_check_counter observation_pressure observation_previous_pressure
  if [[ "$event" == SETUP ]]; then
    cpus=$(getconf _NPROCESSORS_ONLN 2>/dev/null) || cpus=
    clock_ticks=$(getconf CLK_TCK 2>/dev/null) || clock_ticks=
    [[ "$cpus" =~ $observation_uint && "$cpus" != 0 ]] || cpus=unavailable
    [[ "$clock_ticks" =~ $observation_uint && "$clock_ticks" != 0 ]] || clock_ticks=unavailable
    printf 'loupe_ci_boundary event=SETUP segment=%s setup_started_uptime_cs=%s uptime_cs=%s emulator_cpu_ticks=%s host_cpu_pressure_some_us=%s host_online_cpus=%s clock_ticks_per_second=%s\n' \
      "$segment" "$observation_started_uptime" "$observation_uptime" "$ticks" "$observation_pressure" "$cpus" "$clock_ticks"
  else
    printf 'loupe_ci_boundary event=%s segment=%s mode=%s option_key=%s option_value=%s uptime_cs=%s emulator_cpu_ticks=%s host_cpu_pressure_some_us=%s\n' \
      "$event" "$segment" "$mode" "${key:-none}" "${value:-none}" "$observation_uptime" "$ticks" "$observation_pressure"
  fi
}

if [[ "$segment" != all ]]; then
  observation_read_uptime
  observation_started_uptime=$observation_uptime
  if [[ "$observation_uptime" != unavailable ]]; then
    observation_previous_uptime=$observation_uptime
  fi
fi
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
source tests/ci-android-mode-dispatch.bash
if [[ "$segment" != move ]]; then
  prepare_android_modes "$segment" tests/ci-android-modes.txt "$work/expected-modes.txt"
  cp "$work/expected-modes.txt" "$work/dispatch-modes.txt"
fi
# Refuse to attach to a pre-existing emulator, even if it happens to use our port.
devices=$("$adb" devices)
if [[ "$devices" == *"$serial"$'\t'* ]]; then
  echo "$serial already exists; refusing to run CI checks on it." >&2
  exit 1
fi
"$sdk/cmdline-tools/latest/bin/avdmanager" create avd --name "$avd" --package "$image" --device pixel_6 < /dev/null
renderer=swangle
if [[ ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
  renderer=host
fi
"$sdk/emulator/emulator" -avd "$avd" -port "$port" \
  -no-window -no-audio -no-boot-anim -no-snapshot -gpu "$renderer" >"$work/emulator.log" 2>&1 &
emulator_pid=$!
if [[ "$segment" != all ]] && observation_read_emulator_stat 2>/dev/null; then
  observation_starttime=$observation_stat_starttime
fi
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
if [[ "$segment" != all ]]; then
  observation_confirm_emulator
fi
if [[ "$renderer" == host ]]; then
  "$adb" -s "$serial" shell dumpsys SurfaceFlinger | grep 'GLES:'
fi
abi=$("$adb" -s "$serial" shell getprop ro.product.cpu.abilist | tr -d '\r')
case ",$abi," in
  *,arm64-v8a,*) ;;
  *) echo "The emulator cannot install the arm64-v8a Loupe APK (ABIs: $abi)." >&2; exit 1 ;;
esac
if [[ "$segment" =~ ^(all|camera-onward|camera|settings|move)$ ]]; then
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
apk_root=.
if [[ ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
  : "${apk_token:?Missing verification artifact token}"
  apk_root="$work/verification"
  GH_TOKEN="$apk_token" bash tests/ci-android-apks.bash "$apk_root" debug
  apk_root="$work/verification/debug"
fi
"$adb" -s "$serial" install -g "$apk_root/app/build/outputs/apk/debug/app-debug.apk"
"$adb" -s "$serial" install -g "$apk_root/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
python3 -B tests/ci_media_ready.py "$adb" "$serial" "${virtual_volume:-}"
if [[ "$segment" != all ]]; then
  observation_boundary SETUP
fi

# Only expose scan timing for the disposable disk. Never forward MediaProvider text or IDs.
staged_mount_scan() {
  local uuid= scan=
  if [[ -n "${virtual_volume:-}" ]]; then
    uuid=$("$adb" -s "$serial" shell sm list-volumes public 2>/dev/null | tr -d '\r' |
      awk -v wanted="$virtual_volume" '$1 == wanted && $2 == "mounted" {print tolower($3)}') || uuid=
  fi
  if [[ "$uuid" =~ ^[0-9a-f]{4}-[0-9a-f]{4}$ ]]; then
    scan=$("$adb" -s "$serial" logcat -d -v epoch -s MediaProvider:I '*:S' 2>/dev/null |
      LC_ALL=C awk -v uuid="$uuid" '
        $1 ~ /^[0-9]+[.][0-9][0-9][0-9]$/ && $5 == "MediaProvider:" &&
        $6 == "Scanned" && tolower($7) == uuid && $8 == "due" && $9 == "to" &&
        $10 == "REASON_MOUNTED," && $14 == "in" && $15 ~ /^[0-9]+ms,$/ {
          sub(/ms,$/, "", $15)
          end = $1
          duration = $15
        }
        END { if (end) printf "end_wall_ms=%.0f duration_ms=%.0f", end * 1000, duration }
      ') || scan=
  fi
  printf 'staged_mount_scan %s\n' "${scan:-unavailable}"
}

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

viewer_capture() {
  local file
  for file in viewer-exif-before viewer-exif viewer-exif-controls; do
    "$adb" -s "$serial" exec-out run-as jp.nano.rawgallery cat "cache/$file.png" > "$RUNNER_TEMP/$file-$1.png"
  done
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
  # Write directly to stdout, outside the command substitution, so a timeout
  # leaves the interrupted START and all previous END records in the CI log.
  local timing_mode=${label%% *} timing_key= timing_value=
  if [[ "${segment:-all}" != all ]]; then
    if [[ "${2:-}" == mode ]]; then
      timing_key=${11:-}
      timing_value=${12:-}
    else
      timing_key=${2:-}
      timing_value=${3:-}
    fi
    observation_boundary START "$timing_mode" "$timing_key" "$timing_value"
  fi
  local -a budget=()
  if [[ $timing_mode == e2-target-* ]]; then
    budget=(timeout -k 5s 150s)
  fi
  result=$("${budget[@]}" "$adb" -s "$serial" shell am instrument -w -r "$@" < /dev/null 2>"$stderr_file") || status=$?
  if [[ "${segment:-all}" != all ]]; then
    observation_boundary END "$timing_mode" "$timing_key" "$timing_value"
  fi
  printf '%s\n' "$result"
  if [[ -s "$stderr_file" ]]; then cat "$stderr_file" >&2; fi
  if (( status != 0 )); then
    printf 'Instrumentation adb status: %s\n' "$status" >&2
  fi
  case "$timing_mode" in
    library-navigation) expected='INSTRUMENTATION_RESULT: stream=PASS library-tabs gallery-position'; exact=1 ;;
    burst-gap-millis) expected='INSTRUMENTATION_RESULT: stream=PASS burst-gap-millis numbered: ' ;;
    e2-target-start|e2-target-resume) expected="INSTRUMENTATION_RESULT: stream=PASS $timing_mode ";;
    photo-storage-e2-space) expected='INSTRUMENTATION_RESULT: stream=PASS e2 space:' ;;
    photo-storage) expected='INSTRUMENTATION_RESULT: stream=PASS photo storage ' ;;
    photo-storage-legacy-folder) expected='INSTRUMENTATION_RESULT: stream=PASS legacy-folder ' ;;
    photo-storage-archive) expected='INSTRUMENTATION_RESULT: stream=PASS legacy archive move:' ;;
    storage-contracts) expected='INSTRUMENTATION_RESULT: stream=PASS camera-history-migration camera-ledger camera-ledger-teardown index-signature removable-album-persistence'; exact=1 ;;
    camera-history-migration) expected='INSTRUMENTATION_RESULT: stream=PASS CameraSync history migration'; exact=1 ;;
    amazon-retirement-consent-write) expected='INSTRUMENTATION_RESULT: stream=PASS consent writer ' ;;
    amazon-retirement-consent-read) expected='INSTRUMENTATION_RESULT: stream=PASS consent reader ' ;;
    release-upgrade-seed) expected='INSTRUMENTATION_RESULT: stream=PASS seeded synthetic MediaStore photos, history, ranking, tags and encrypted API settings'; exact=1 ;;
    release-upgrade-verify) expected='INSTRUMENTATION_RESULT: stream=PASS non-debuggable upgrade kept photos, history, ranking, tags and encrypted API settings'; exact=1 ;;
    camera-ledger) expected='INSTRUMENTATION_RESULT: stream=PASS camera ledger:' ;;
    camera-ledger-teardown) expected='INSTRUMENTATION_RESULT: stream=PASS camera ledger teardown:' ;;
    foreground-preview-lanes) expected='INSTRUMENTATION_RESULT: stream=PASS foreground preview:' ;;
    preparation-screen-off) expected='INSTRUMENTATION_RESULT: stream=PASS screen-off charging JobScheduler 7013 ' ;;
    *) expected='INSTRUMENTATION_RESULT: stream=PASS ' ;;
  esac
  if (( status != 0 )) || ! awk -v expected="$expected" -v exact="$exact" -v mode="$timing_mode" '
    mode == "library-navigation" &&
      /(^|[^[:alnum:]_])(SKIP|UNVERIFIED)([^[:alnum:]_]|$)/ { bad = 1 }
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
    elif [[ "$timing_mode" == camera-pilot-staged-transfer ]]; then
      staged_mount_scan
    elif [[ "$label" == camera-pilot-staged-transfer-ui || "$label" == camera-pilot-staged-transfer-ui\ \(*\) ]] &&
        grep -Fxq 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.' <<< "$result"; then
      staged_exit_reason "$started" "$result"
    fi
    if (( status != 0 )); then return "$status"; fi
    echo "$label did not report PASS." >&2
    return 1
  fi
  if [[ ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
    local -a captures=()
    case "${segment:-}/$label" in
      'sharing/album-library (libraryFixture=true)') captures=(library-settings.png) ;;
      camera/camera-pilot-import-progress)
        captures=(consistency-checks/import-progress-video-{copy,verify}.png)
        captures+=(consistency-checks/import-progress-photo-{quick,long,next}.png)
        ;;
      */e2-transfer-dashboard) captures=(e2-pending-dashboard.png) ;;
      sharing/photo-edit) captures=(external-editor.png) ;;
      settings/dashboard-layout)
        captures=(dashboard-checks/{320-1.3,400-1.0}-{waiting,running,transfer,complete}.png)
        captures+=(dashboard-checks/{320-1.3,400-1.0}-storage-connected-middle.png)
        captures+=(dashboard-checks/{320-1.3,400-1.0}-storage-{connected,disconnected}{,-bottom}.png)
        captures+=(dashboard-checks/{320-1.3,400-1.0}-{stages,inventory,unavailable,stage0,stage2,thermal,space,detail2}.png)
        captures+=(dashboard-checks/e2-space-{choice,verified,confirm}.png)
        captures+=(dashboard-checks/e2-day-{320,400}-{entry,list,choice,verified,confirm,complete}.png)
        captures+=(dashboard-checks/photo-review-{waiting,results,filter,filtered,zoom,groups,compare,compare-narrow,many,grid-narrow}.png)
        ;;
      settings/diagnostic-failures) captures=(diagnostics-source-busy.png) ;;
    esac
    local capture_path screenshot
    for capture_path in "${captures[@]}"; do
      screenshot="$RUNNER_TEMP/gallery-ui-${capture_path##*/}"
      "$adb" -s "$serial" exec-out run-as jp.nano.rawgallery cat "cache/$capture_path" > "$screenshot" || return 1
      [[ -s "$screenshot" ]] || return 1
    done
  fi
  if [[ "$label" == viewer-load && "${segment:-}" == ranking && ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
    viewer_capture normal
    "$adb" -s "$serial" exec-out run-as jp.nano.rawgallery cat cache/viewer-synthetic.jpg > "$work/viewer-synthetic.jpg"
  elif [[ "$label" == 'burst-gap-millis (numbered=true)' && "${segment:-}" == ranking && ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
    local stage
    for stage in three four; do
      "$adb" -s "$serial" exec-out run-as jp.nano.rawgallery cat "cache/live-$stage.png" > "$RUNNER_TEMP/viewer-exif-live-$stage.png" || return 1
      [[ -s "$RUNNER_TEMP/viewer-exif-live-$stage.png" ]] || return 1
    done
  elif [[ "$label" == burst && "${segment:-}" == ranking && ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
    "$adb" -s "$serial" exec-out run-as jp.nano.rawgallery cat cache/select-grid.png > "$RUNNER_TEMP/viewer-exif-select-grid.png"
  elif [[ "$label" == camera-pilot-sd-usb-reprobe && "${segment:-}" == camera && ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
    local state
    for state in prior-source permission-required; do
      "$adb" -s "$serial" exec-out run-as jp.nano.rawgallery cat "cache/camera-sd-usb-reprobe/400-1.0-$state.png" > "$RUNNER_TEMP/sd-reader-$state.png" || return 1
      [[ -s "$RUNNER_TEMP/sd-reader-$state.png" ]] || return 1
    done
  elif [[ "$label" == 'removable-album (captureAlbum=true)' && "${segment:-}" == camera && ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
    local stage file
    for stage in unmounted waiting indexing provisional photos photo-wait; do
      file="album-regression-$stage.png"
      "$adb" -s "$serial" exec-out run-as jp.nano.rawgallery cat "cache/$file" > "$RUNNER_TEMP/$file" || return 1
      [[ -s "$RUNNER_TEMP/$file" ]] || return 1
    done
  fi
}

if [[ "$segment" == move ]]; then
  component=jp.nano.rawgallery.sd162.test/jp.nano.rawgallery.ArchiveInstrumentation
  for mode in photo-storage photo-storage-archive photo-storage-e2-space; do
    run_instrumentation "$mode" -e mode "$mode" "$component" </dev/null
  done
  run_instrumentation photo-storage-legacy-folder -e mode photo-storage-legacy-folder -e legacy_case success "$component" </dev/null
  run_instrumentation photo-storage-legacy-folder -e mode photo-storage-legacy-folder -e legacy_case journal "$component" </dev/null
  # The freshly partitioned loop volume is the only allowed target. The app has no account.
  package=jp.nano.rawgallery.sd162
  card=$("$adb" -s "$serial" shell sm list-volumes public | tr -d '\r' |
    awk -v volume="$virtual_volume" '$1 == volume && $2 == "mounted" {print tolower($3)}')
  [[ "$card" =~ ^[a-f0-9]{4}-[a-f0-9]{4}$ ]]
  "$adb" -s "$serial" shell appops set --uid "$package" MANAGE_EXTERNAL_STORAGE allow
  "$adb" -s "$serial" shell svc wifi enable
  "$adb" -s "$serial" shell svc power stayon false
  "$adb" -s "$serial" shell dumpsys battery unplug
  "$adb" -s "$serial" shell settings put system show_touches 1
  evidence="${RUNNER_TEMP:-$work}/e2-target"
  mkdir -p "$evidence"
  for phase in start resume; do
    "$adb" -s "$serial" shell am force-stop "$package"
    if [[ $phase == resume ]]; then
      "$adb" -s "$serial" shell wm size 960x1920
      "$adb" -s "$serial" shell wm density 480
      "$adb" -s "$serial" shell settings put system font_scale 1.3
    fi

    "$adb" -s "$serial" shell input keyevent KEYCODE_WAKEUP
    "$adb" -s "$serial" shell wm dismiss-keyguard

    # Signal exactly our recorder and let it finalize the MP4 before pulling it.
    movie="/data/local/tmp/e2-target-$phase.mp4"
    "$adb" -s "$serial" shell "echo \$\$ > $movie.pid && exec screenrecord --size 540x1200 --bit-rate 3000000 --time-limit 120 $movie" &
    recording=$!
    deadline=$((SECONDS + 12))
    until "$adb" -s "$serial" shell test -e "$movie"; do
      if ! kill -0 "$recording" 2>/dev/null || (( SECONDS >= deadline )); then
        echo 'Could not start synthetic target screen recording' >&2
        exit 1
      fi
      sleep 1
    done
    outcome=0
    run_instrumentation "e2-target-$phase" -e mode "e2-target-$phase" -e virtualCard "$card" "$component" || outcome=$?
    recorder=$("$adb" -s "$serial" shell cat "$movie.pid" | tr -d '\r')
    [[ $recorder =~ ^[1-9][0-9]*$ ]]
    if kill -0 "$recording" 2>/dev/null; then
      "$adb" -s "$serial" shell kill -INT "$recorder"
    fi
    wait "$recording"
    "$adb" -s "$serial" pull "$movie" "$evidence/$phase.mp4"
    python3 - "$evidence/$phase.mp4" <<'PYVIDEO'
import pathlib, sys
body = pathlib.Path(sys.argv[1]).read_bytes()
if body[4:8] != b"ftyp" or b"moov" not in body or b"mdat" not in body:
    raise SystemExit("Incomplete synthetic target screen recording")
PYVIDEO
    if (( outcome != 0 )); then exit "$outcome"; fi
    for state in review confirmation waiting cancel paused-before-first paused; do
      if [[ "$phase" == resume ]]; then break; fi
      "$adb" -s "$serial" exec-out run-as "$package" cat "cache/target-$state.png" > "$evidence/$state.png"
      [[ -s "$evidence/$state.png" ]]
    done
  done
  for state in restarted complete; do
    "$adb" -s "$serial" exec-out run-as "$package" cat "cache/target-$state.png" > "$evidence/$state.png"
    [[ -s "$evidence/$state.png" ]]
  done
  exit 0
fi

run_android_modes "$segment" "$work/expected-modes.txt" "$work/dispatch-modes.txt" \
  "$work/completed-modes.txt"

component=jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation
if [[ "$segment" == sharing ]]; then
  # Last checks on this disposable AVD. Each invocation must observe no network.
  "$adb" -s "$serial" shell cmd connectivity airplane-mode enable
  "$adb" -s "$serial" shell svc wifi disable
  "$adb" -s "$serial" shell svc data disable
  consent_run="ci-$RANDOM-$RANDOM"
  for phase in write read; do
    mode="amazon-retirement-consent-$phase"
    run_instrumentation "$mode" -e mode "$mode" -e disposable-avd true -e consent-run "$consent_run" "$component"
    if [[ "$phase" == write ]]; then
      "$adb" -s "$serial" shell am force-stop jp.nano.rawgallery
    fi
  done
fi

if [[ "$segment" =~ ^(all|camera-onward|settings)$ ]]; then
  if [[ ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
    GH_TOKEN="$apk_token" bash tests/ci-android-apks.bash "$work/verification" extra
    apk_root="$work/verification/extra"
  fi
  "$adb" -s "$serial" install -g "$apk_root/raw-experiment/build/outputs/apk/debug/raw-experiment-debug.apk"
  "$adb" -s "$serial" install -g "$apk_root/raw-experiment/build/outputs/apk/androidTest/debug/raw-experiment-debug-androidTest.apk"
  run_instrumentation 'raw-edit-full' -e full true \
    jp.nano.rawgallery.rawexperiment.test/jp.nano.rawgallery.RawEditInstrumentation </dev/null
  if [[ "${LOUPE_VERIFY_RELEASE_RAW:-false}" == true ]]; then
    # The verify job signs Release and the already installed instrumentation APK with the same key.
    release_apk="$apk_root/app/build/outputs/apk/release/app-release.apk"
    if [[ ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
      tested_sha=$(sha256sum "$release_apk" | cut -d ' ' -f 1)
      [[ $("$adb" -s "$serial" shell pm clear jp.nano.rawgallery) == Success ]]
      "$adb" -s "$serial" shell pm grant jp.nano.rawgallery android.permission.READ_MEDIA_IMAGES
      run_instrumentation release-upgrade-seed -e mode release-upgrade-seed "$component"
    fi
    "$adb" -s "$serial" install -r "$release_apk"
    if [[ ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
      run_instrumentation release-upgrade-verify -e mode release-upgrade-verify "$component"
    fi
    [[ $("$adb" -s "$serial" shell pm clear jp.nano.rawgallery) == Success ]]
    run_instrumentation 'diagnostic-local-export' -e mode diagnostic-local-export \
      jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation </dev/null
    if [[ ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
      echo "release-sha=$tested_sha" >> "$GITHUB_OUTPUT"
    fi
  fi
fi

# Last check on the disposable ranking AVD. Keep the normal viewport for every other mode.
if [[ "$segment" == ranking && ${LOUPE_CI_ARTIFACTS:-false} == true ]]; then
  "$adb" -s "$serial" shell wm size 960x1920
  "$adb" -s "$serial" shell wm density 480
  "$adb" -s "$serial" shell settings put system font_scale 1.3
  "$adb" -s "$serial" shell am force-stop jp.nano.rawgallery
  "$adb" -s "$serial" shell pm revoke jp.nano.rawgallery android.permission.ACCESS_MEDIA_LOCATION
  "$adb" -s "$serial" push "$work/viewer-synthetic.jpg" /sdcard/Pictures/LoupeViewerSynthetic.jpg
  run_instrumentation viewer-load-narrow -e mode viewer-load -e viewer_external true "$component" </dev/null
  viewer_capture narrow
fi
