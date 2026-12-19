# Sourced by ci-android-instrumentation.sh and its host regression.
prepare_android_modes() {
  local segment=$1 source_list=$2 expected=$3
  LC_ALL=C awk -v segment="$segment" '
    BEGIN {
      split_four = segment ~ /^(ranking|sharing|camera|settings)$/
      part = "ranking"
    }
    /^[[:blank:]]*($|#)/ { next }
    (NF != 1 && NF != 3) || $1 !~ /^[a-z0-9][a-z0-9-]*$/ ||
        (NF == 3 && ($2 == "mode" || $2 !~ /^[A-Za-z][A-Za-z0-9_]*$/ ||
                     $3 !~ /^[A-Za-z0-9_.-]+$/)) {
      printf "Invalid Android instrumentation mode at %s:%d.\n", FILENAME, FNR > "/dev/stderr"
      invalid = 1
      next
    }
    $1 == "camera-pilot-usb-launch" { camera_started = 1 }
    split_four && ($1 == "selected-tags" || $1 == "camera-pilot-usb-launch" || $1 == "sheets") {
      if ($1 == "selected-tags" && part == "ranking") part = "sharing"
      else if ($1 == "camera-pilot-usb-launch" && part == "sharing") part = "camera"
      else if ($1 == "sheets" && part == "camera") part = "settings"
      else invalid = 1
    }
    (split_four && part == segment) || segment == "all" || (segment == "before-camera" && !camera_started) ||
        (segment == "camera-onward" && camera_started) {
      print (NF == 1 ? $1 : $1 " " $2 " " $3)
      rows++
    }
    END {
      if (split_four && (part != "settings" || invalid)) {
        print "Invalid four-way Android instrumentation boundaries." > "/dev/stderr"
        invalid = 1
      }
      if (segment != "all" && !camera_started) {
        print "Missing camera-pilot-usb-launch segment boundary." > "/dev/stderr"
        invalid = 1
      }
      if (!rows) {
        printf "No Android instrumentation modes configured for %s.\n", segment > "/dev/stderr"
        invalid = 1
      }
      exit invalid
    }
  ' "$source_list" > "$expected"
}

run_android_modes() {
  local segment=$1 expected=$2 dispatch=$3 completed=$4
  local row mode key value extra canonical status=0 expected_count completed_count
  local -a args
  : > "$completed" || return
  # The parent owns fd 3. Every command in the runner, including adb shell date,
  # gets empty stdin and cannot consume the next mode.
  while IFS= read -r -u 3 row; do
    IFS=' ' read -r mode key value extra <<< "$row"
    canonical="$mode${key:+ $key $value}"
    if [[ -z "$mode" || "$canonical" != "$row" ]]; then
      echo 'Invalid row in Android instrumentation dispatch list.' >&2
      status=1
      break
    fi
    args=(-e width 400 -e font 1.0)
    if [[ -n "$key" ]]; then
      args+=(-e "$key" "$value")
    fi
    run_instrumentation "$mode${key:+ ($key=$value)}" -e mode "$mode" \
      "${args[@]}" jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation \
      </dev/null 3<&- || { status=$?; break; }
    printf '%s\n' "$canonical" >> "$completed" || return
  done 3< "$dispatch" || return

  expected_count=$(awk 'END {print NR}' "$expected") || return
  completed_count=$(awk 'END {print NR}' "$completed") || return
  printf 'Android instrumentation manifest: segment=%s expected=%s completed=%s\n' \
    "$segment" "$expected_count" "$completed_count"
  if (( status != 0 )); then return "$status"; fi
  if (( expected_count == 0 )) || ! cmp -s "$expected" "$completed"; then
    echo 'Android instrumentation completed rows do not match the expected modes in order.' >&2
    return 1
  fi
}
