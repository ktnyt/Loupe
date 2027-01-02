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
renderer=host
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
if [[ "$segment" =~ ^(all|camera-onward|camera|settings|move|ranking)$ ]]; then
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
out="$RUNNER_TEMP/recording"
mkdir -p "$out/frames"
phone(){ "$adb" -s "$serial" "$@"; }
phone shell wm size 720x1600
phone shell wm density 320
phone shell pm grant jp.nano.rawgallery android.permission.POST_NOTIFICATIONS
phone shell svc power stayon true
phone shell dumpsys battery set ac 1
phone shell dumpsys battery set status 2
[[ "$virtual_volume" =~ ^public:7,[0-9]+$ ]]
demo_card=$(phone shell sm list-volumes public | tr -d '\r' | awk -v v="$virtual_volume" '$1==v && $2=="mounted"{print tolower($3)}')
[[ "$demo_card" =~ ^[0-9a-f]{4}-[0-9a-f]{4}$ ]]
phone shell am instrument -w -r -e mode dashboard -e demoCard "$demo_card" jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation > "$out/result.txt" &
runner=$!
for n in $(seq 1 300); do
  if phone shell run-as jp.nano.rawgallery ls files/record-ready >/dev/null 2>&1; then break; fi
  if ! kill -0 "$runner"; then cat "$out/result.txt"; exit 1; fi
  sleep 0.5
done
phone shell screenrecord --size 720x1600 --bit-rate 3000000 --time-limit 168 /sdcard/cloud-status.mp4 > "$out/recorder.txt" 2>&1 &
rec=$!
phone emu screenrecord start --time-limit 169 "$work/backup.webm" || true
(
  for n in $(seq 1 300);do
    if phone shell run-as jp.nano.rawgallery ls files/eject-ready >/dev/null 2>&1;then
      [[ "$virtual_volume" =~ ^public:7,[0-9]+$ ]] || exit 1
      phone shell sm unmount "$virtual_volume"
      sleep 5
      phone shell cmd statusbar expand-notifications
      sleep 4
      phone shell cmd statusbar collapse
      sleep 3
      phone shell sm mount "$virtual_volume"
      exit 0
    fi
    kill -0 "$runner" 2>/dev/null || exit 1
    sleep .4
  done
  exit 1
) &
remount=$!
wait "$runner" || true
wait "$remount" || echo "No card event"
cat "$out/result.txt"
phone logcat -d -s LoupeVideo:I LoupeE2Flow:I > "$out/observations.txt"
phone shell 'kill -2 $(pidof screenrecord)' || true
wait "$rec" || true
phone emu screenrecord stop || true
sleep 2
phone pull /sdcard/cloud-status.mp4 "$out/cloud-status.mp4" || true
if ! ffprobe -v error "$out/cloud-status.mp4"; then
  cat "$out/recorder.txt"
  ffmpeg -y -loglevel error -i "$work/backup.webm" -c:v libx264 -preset veryfast "$out/cloud-status.mp4"
fi
ffmpeg -loglevel error -i "$out/cloud-status.mp4" -vf fps=2,scale=396:-2 -q:v 2 "$out/frames/%03d.jpg"
grep 'PASS dashboard video' "$out/result.txt"

phone shell am instrument -w -r -e mode e2-transfer-dashboard jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation | tee "$out/dashboard-checks.txt"
grep 'PASS e2 transfer dashboard' "$out/dashboard-checks.txt"
