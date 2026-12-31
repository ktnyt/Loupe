#!/usr/bin/env python3
"""Exercise the CI runner's dispatch and result gates without booting an emulator."""

import io
import os
from contextlib import redirect_stdout
from unittest.mock import patch

import ci_media_ready
from pathlib import Path
import re
import selectors
import signal
import subprocess
import tempfile
import time
import unittest


RUNNER = Path(__file__).resolve().with_name("ci-android-instrumentation.sh")
MANIFEST = RUNNER.with_name("ci-android-modes.txt")
COMPONENT = "jp.nano.rawgallery.test/jp.nano.rawgallery.ArchiveInstrumentation"
HISTORY = "INSTRUMENTATION_RESULT: stream=PASS CameraSync history migration\n"
CONFIDENCE = "INSTRUMENTATION_RESULT: stream=PASS confidence SQLite: v1/v2 migration\n"
LEDGER = "INSTRUMENTATION_RESULT: stream=PASS camera ledger: cross-route receipts\n"
TEARDOWN = "INSTRUMENTATION_RESULT: stream=PASS camera ledger teardown: exception and error primary\n"
PASS_CODE = "INSTRUMENTATION_CODE: -1\n"
NANO = "INSTRUMENTATION_RESULT: stream=PASS synthetic nano\n"
VIEWER = "INSTRUMENTATION_RESULT: stream=PASS synthetic viewer\n"
LOGCAT_FIXTURES = {
    "nano-background": ("LoupeNanoFixture:E", "E LoupeNanoFixture: synthetic geometry\n"),
    "viewer-screen": ("LoupeViewerTap:I", "I LoupeViewerTap: result fit=false\n"),
}
LOGCAT_ERROR = "synthetic logcat failure\n"

# Only this function is evaluated. The surrounding script can create or connect to an AVD.
FUNCTION = re.compile(r"^run_instrumentation\(\) \{\n.*?^\}$", re.MULTILINE | re.DOTALL)
INVOKE = """
set -euo pipefail
work=$PWD
adb="$work/adb"
serial=emulator-5998
"""
FAKE_ADB = r"""#!/usr/bin/env bash
set -eu
printf '%s\n' "$#" "$@" >> calls.txt
if [[ $# == 11 &&
      "$*" == "-s emulator-5998 shell am instrument -w -r -e mode $EXPECTED_MODE $EXPECTED_COMPONENT" ]]; then
  cat stdout.txt
  cat stderr.txt >&2
  exit "$ADB_STATUS"
fi
if [[ -n $EXPECTED_LOGCAT_TAG && $# == 7 &&
      "$*" == "-s emulator-5998 logcat -d -s $EXPECTED_LOGCAT_TAG *:S" ]]; then
  if (( LOGCAT_STATUS == 0 )); then
    printf '%s' "$LOGCAT_LINE"
  else
    printf '%s' "$LOGCAT_ERROR" >&2
  fi
  exit "$LOGCAT_STATUS"
fi
printf 'Unexpected fake adb arguments\n' >&2
exit 99
"""


class InstrumentationResultTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        match = FUNCTION.search(RUNNER.read_text(encoding="utf-8"))
        if match is None:
            raise AssertionError("Could not extract run_instrumentation from the CI runner")
        cls.function = match.group()

    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix="loupe-instrumentation-test-")
        self.addCleanup(directory.cleanup)
        self.work = Path(directory.name)
        adb = self.work / "adb"
        adb.write_text(FAKE_ADB, encoding="utf-8")
        adb.chmod(0o700)

    def check_result(
        self, mode, stdout, *, stderr="", adb_status=0, expected_status=0, logcat_status=None
    ):
        calls = self.work / "calls.txt"
        calls.write_text("", encoding="utf-8")
        (self.work / "stdout.txt").write_text(stdout, encoding="utf-8")
        (self.work / "stderr.txt").write_text(stderr, encoding="utf-8")
        logcat_tag, logcat_line = LOGCAT_FIXTURES.get(mode, ("", ""))
        result = subprocess.run(
            [
                "bash",
                "-c",
                INVOKE + self.function + '\nrun_instrumentation "$1" -e mode "$1" "$2"',
                "instrumentation-test",
                mode,
                COMPONENT,
            ],
            cwd=self.work,
            env={
                "PATH": os.environ.get("PATH", os.defpath),
                "EXPECTED_MODE": mode,
                "EXPECTED_COMPONENT": COMPONENT,
                "ADB_STATUS": str(adb_status),
                "LOGCAT_STATUS": str(0 if logcat_status is None else logcat_status),
                "EXPECTED_LOGCAT_TAG": logcat_tag,
                "LOGCAT_LINE": logcat_line,
                "LOGCAT_ERROR": LOGCAT_ERROR,
            },
            text=True,
            capture_output=True,
            timeout=10,
        )
        self.assertEqual(result.returncode, expected_status, (result.stdout, result.stderr))
        expected_calls = [
            "11", "-s", "emulator-5998", "shell", "am", "instrument", "-w", "-r",
            "-e", "mode", mode, COMPONENT,
        ]
        if logcat_status is not None:
            expected_calls += [
                "7", "-s", "emulator-5998", "logcat", "-d", "-s", logcat_tag, "*:S",
            ]
        self.assertEqual(calls.read_text(encoding="utf-8").splitlines(), expected_calls)
        # Bash command substitution removes trailing newlines, and the runner writes one back.
        self.assertEqual(
            result.stdout,
            f"\nRunning Android instrumentation: {mode}\n"
            + stdout.rstrip("\n") + "\n" + (logcat_line if logcat_status == 0 else ""),
        )
        if adb_status:
            stderr += f"Instrumentation adb status: {adb_status}\n"
        if logcat_status:
            stderr += LOGCAT_ERROR
        if expected_status == 1 and not adb_status:
            stderr += f"{mode} did not report PASS.\n"
        self.assertEqual(result.stderr, stderr)

    def test_staged_failure_reports_only_owned_disk_scan_timing(self):
        helper = re.search(
            r"^staged_mount_scan\(\) \{\n.*?^\}$", RUNNER.read_text(), re.MULTILINE | re.DOTALL
        ).group()
        script = INVOKE + helper + "\n" + self.function + """
virtual_volume=public:7,1
adb=adb
adb() {
  case "$3" in
    shell) if [[ "$4" == sm ]]; then echo 'public:7,1 mounted AB12-CD34'; else return 7; fi ;;
    logcat) cat scans ;;
    *) exit 99 ;;
  esac
}
run_instrumentation camera-pilot-staged-transfer
"""
        line = ("1797544285.318 1507 2064 I MediaProvider: Scanned ab12-cd34 due to "
                "REASON_MOUNTED, found 22 items in 117ms, 2 inserts 0 updates 0 deletes\n")
        noise = line.replace("ab12-cd34", "0000-1111") + line.replace("117ms", "private")
        for rows, expected in [
            (noise, "unavailable"),
            (line + noise, "end_wall_ms=1797544285318 duration_ms=117"),
        ]:
            (self.work / "scans").write_text(rows)
            result = subprocess.run(
                ["bash", "-c", script], cwd=self.work, text=True, capture_output=True, timeout=10
            )
            self.assertEqual(result.returncode, 7)
            self.assertEqual(result.stdout.splitlines()[-1], "staged_mount_scan " + expected)
            self.assertEqual(result.stderr, "Instrumentation adb status: 7\n")
            self.assertNotIn("private", result.stdout)
            self.assertNotIn("cd34", result.stdout)

    def test_upgrade_and_restart_require_phase_specific_witness(self):
        for mode, evidence in (
            ("amazon-retirement-consent-write", "consent writer ci-1 pid=10"),
            ("amazon-retirement-consent-read", "consent reader ci-1 writer pid=10"),
            ("release-upgrade-seed", "seeded synthetic MediaStore photos, history, ranking, tags and encrypted API settings"),
            ("release-upgrade-verify", "non-debuggable upgrade kept photos, history, ranking, tags and encrypted API settings"),
        ):
            with self.subTest(mode=mode):
                self.check_result(mode, "INSTRUMENTATION_RESULT: stream=PASS " + evidence + "\n" + PASS_CODE)
                self.check_result(mode, HISTORY + PASS_CODE, expected_status=1)

    def test_canonical_mode_results(self):
        for mode, stream in (
            ("camera-history-migration", HISTORY),
            ("camera-ledger", LEDGER),
            ("camera-ledger-teardown", TEARDOWN),
        ):
            with self.subTest(mode=mode):
                self.check_result(mode, stream + PASS_CODE)

    def test_storage_batch_requires_all_members_once_in_order(self):
        names = "camera-history-migration camera-ledger camera-ledger-teardown index-signature removable-album-persistence".split()
        modes = [row.split()[0] for row in MANIFEST.read_text().splitlines() if row.strip() and not row.startswith("#")]
        self.assertEqual(modes.count("storage-contracts"), 1)
        self.assertTrue(set(names).isdisjoint(modes))
        for order in (names, names[:-1], names + names[:1], names[::-1], ["host"]):
            for label in ("storage-contracts", "storage-contracts (width=400)"):
                with self.subTest(order=order, label=label):
                    stream = "INSTRUMENTATION_RESULT: stream=PASS " + " ".join(order) + "\n"
                    self.check_result(label, stream + PASS_CODE, expected_status=0 if order == names else 1)

    def test_burst_gap_requires_the_numbered_grid_after_the_common_checks(self):
        rows = [line.split() for line in MANIFEST.read_text().splitlines()]
        self.assertEqual(
            [row for row in rows if row and row[0] == "burst-gap-millis"],
            [["burst-gap-millis", "numbered", "true"]],
        )
        label = "burst-gap-millis (numbered=true)"
        common = "411dp-font1.0 numeric keyboard, visible validation"
        for marker, status in (("burst-gap-millis numbered: ", 0), ("", 1)):
            self.check_result(
                label, f"INSTRUMENTATION_RESULT: stream=PASS {marker}{common}\n" + PASS_CODE,
                expected_status=status,
            )

    def test_shared_ui_fixtures_require_both_results_in_order(self):
        rows = [line.split() for line in MANIFEST.read_text().splitlines()]
        names = {"library-navigation", "library-tabs", "gallery-position"}
        self.assertEqual(
            [row for row in rows if row and row[0] in names],
            [["library-navigation", "libraryFixture", "true"]],
        )
        for result in ("library-tabs gallery-position", "gallery-position", "library-tabs",
                       "gallery-position library-tabs", "library-tabs gallery-position SKIP"):
            stream = f"INSTRUMENTATION_RESULT: stream=PASS {result}\n"
            self.check_result("library-navigation (libraryFixture=true)",
                              stream + PASS_CODE, expected_status=0 if result == "library-tabs gallery-position" else 1)

    def test_shared_ui_fixtures_reject_incomplete_output(self):
        for mode, result, logcat in (
            ("library-navigation (libraryFixture=true)", "library-tabs gallery-position", None),
        ):
            stream = f"INSTRUMENTATION_RESULT: stream=PASS {result}"
            for extra in (" SKIP delayed", "\nSKIP case", "\nINSTRUMENTATION_STATUS: stream=UNVERIFIED rich data"):
                with self.subTest(mode=mode, extra=extra):
                    self.check_result(mode, stream + extra + "\n" + PASS_CODE,
                                      expected_status=1, logcat_status=logcat)

    def test_accepted_output_variants(self):
        for name, stdout, stderr in (
            (
                "normal progress status",
                "INSTRUMENTATION_STATUS: stream=synthetic progress\n"
                "INSTRUMENTATION_STATUS_CODE: 0\n" + LEDGER + PASS_CODE,
                "",
            ),
            ("blank tail", LEDGER + PASS_CODE + "\n \t\n\n", ""),
            ("stderr noise", LEDGER + PASS_CODE, "synthetic adb warning\n"),
            ("multiline payload", LEDGER + "second result line\nthird result line\n" + PASS_CODE, ""),
        ):
            with self.subTest(name=name):
                self.check_result("camera-ledger", stdout, stderr=stderr)

    def test_rejected_output_variants(self):
        for name, stdout, stderr in (
            ("no stream", PASS_CODE, ""),
            ("no PASS", "INSTRUMENTATION_RESULT: stream=synthetic failure\n" + PASS_CODE, ""),
            ("no code", LEDGER, ""),
            ("wrong code", LEDGER + "INSTRUMENTATION_CODE: 0\n", ""),
            ("stderr PASS", PASS_CODE, LEDGER + PASS_CODE),
            ("duplicate code", LEDGER + PASS_CODE + PASS_CODE, ""),
            ("duplicate stream", LEDGER + LEDGER + PASS_CODE, ""),
            ("foreign mode", CONFIDENCE + PASS_CODE, ""),
            ("short error", LEDGER + "INSTRUMENTATION_RESULT: shortMsg=synthetic error\n" + PASS_CODE, ""),
            ("long error", LEDGER + "INSTRUMENTATION_RESULT: longMsg=synthetic error\n" + PASS_CODE, ""),
            ("failed", LEDGER + "INSTRUMENTATION_FAILED: synthetic failure\n" + PASS_CODE, ""),
            ("aborted", LEDGER + "INSTRUMENTATION_ABORTED: synthetic abort\n" + PASS_CODE, ""),
            ("code before stream", PASS_CODE + LEDGER, ""),
            ("late failure", LEDGER + PASS_CODE + "INSTRUMENTATION_STATUS: Error=late failure\n", ""),
        ):
            with self.subTest(name=name):
                self.check_result("camera-ledger", stdout, stderr=stderr, expected_status=1)

    def test_status_failure_is_retained_before_pass(self):
        error = "INSTRUMENTATION_STATUS: Error=synthetic failure\n"
        negative_code = "INSTRUMENTATION_STATUS_CODE: -2\n"
        for record in (error, negative_code, error + negative_code):
            with self.subTest(record=record):
                self.check_result("camera-ledger", record + LEDGER + PASS_CODE, expected_status=1)

    def test_teardown_rejects_sibling_ledger_result(self):
        self.check_result("camera-ledger-teardown", LEDGER + PASS_CODE, expected_status=1)

    def test_history_requires_exact_result(self):
        with self.subTest(name="suffix"):
            self.check_result(
                "camera-history-migration",
                HISTORY.rstrip("\n") + " synthetic suffix\n" + PASS_CODE,
                expected_status=1,
            )
        with self.subTest(name="plural"):
            self.check_result(
                "camera-history-migration",
                HISTORY.replace("migration", "migrations") + PASS_CODE,
                expected_status=1,
            )

    def test_preserves_adb_failure_and_output_even_with_pass(self):
        self.check_result(
            "camera-ledger",
            LEDGER + PASS_CODE,
            stderr="synthetic transport stderr\n",
            adb_status=7,
            expected_status=7,
        )


    def test_nano_parser_failure_collects_logcat(self):
        self.check_result("nano-background", NANO + PASS_CODE)
        self.check_result("nano-background", NANO, expected_status=1, logcat_status=0)

    def test_nano_logcat_does_not_replace_adb_failure(self):
        for logcat_status in (0, 9):
            with self.subTest(logcat_status=logcat_status):
                self.check_result(
                    "nano-background",
                    NANO + PASS_CODE,
                    stderr="synthetic transport stderr\n",
                    adb_status=7,
                    expected_status=7,
                    logcat_status=logcat_status,
                )

    def test_viewer_collects_only_after_its_own_failure(self):
        self.check_result("viewer-screen", VIEWER + PASS_CODE)
        for logcat_status in (0, 9):
            with self.subTest(logcat_status=logcat_status):
                self.check_result(
                    "viewer-screen", VIEWER, expected_status=1, logcat_status=logcat_status
                )
        self.check_result("gallery-screen", VIEWER, expected_status=1)

    def test_viewer_logcat_does_not_replace_adb_failure(self):
        for logcat_status in (0, 9):
            with self.subTest(logcat_status=logcat_status):
                self.check_result(
                    "viewer-screen",
                    VIEWER + PASS_CODE,
                    stderr="synthetic transport stderr\n",
                    adb_status=7,
                    expected_status=7,
                    logcat_status=logcat_status,
                )


# ADB's date helper can read stdin before the instrumentation subprocess runs.
DISPATCH_ADB = r"""#!/usr/bin/env bash
set -eu
if { : <&3; } 2>/dev/null; then
  cat <&3 >> fd3.txt
  exit 96
fi
if [[ "$3" == shell && "$4" == "date '+%Y-%m-%d %H:%M:%S.%N'" ]]; then
  cat > date-stdin.txt
  printf '2026-12-02 15:30:00.000000000\n'
  exit 0
fi
[[ "$3 $4 $5 $6 $7" == 'shell am instrument -w -r' ]]
shift 7
printf '%s\n' "$*" >> dispatched.txt
if [[ "$3" == "${BLOCKING_MODE:-}" ]]; then
  : > blocked.txt
  exec sleep 30
fi
[[ "$3" != "${FAILING_MODE:-}" ]] || exit 7
case "$3" in
  library-navigation) stream='library-tabs gallery-position' ;;
  burst-gap-millis) stream='burst-gap-millis numbered: host dispatch' ;;
  storage-contracts) stream='camera-history-migration camera-ledger camera-ledger-teardown index-signature removable-album-persistence' ;;
  camera-history-migration) stream='CameraSync history migration' ;;
  camera-ledger) stream='camera ledger: host dispatch' ;;
  camera-ledger-teardown) stream='camera ledger teardown: host dispatch' ;;
  foreground-preview-lanes) stream='foreground preview: host dispatch' ;;
  preparation-screen-off) stream='screen-off charging JobScheduler 7013 host dispatch' ;;
  *) stream='host dispatch' ;;
esac
printf 'INSTRUMENTATION_RESULT: stream=PASS %s\nINSTRUMENTATION_CODE: %s\n' "$stream" "${RESULT_CODE:--1}"
"""
DISPATCH_MODES = """# This helper reads stdin in the middle of dispatch.
camera-pilot-staged-transfer-ui
  camera-pilot-usb-launch
camera-pilot-usb-launch-choice  choice   on
camera-pilot-usb-launch-choice\tchoice\tverify-on
archive-scan
"""
DISPATCH_ROWS = [
    "camera-pilot-staged-transfer-ui",
    "camera-pilot-usb-launch",
    "camera-pilot-usb-launch-choice choice on",
    "camera-pilot-usb-launch-choice choice verify-on",
    "archive-scan",
]
DISPATCH_SETUP = """
segment=$2
source "$1"
prepare_android_modes "$2" modes.txt expected.txt
cp expected.txt dispatch.txt
"""
DISPATCH_RUN = '\nrun_android_modes "$2" expected.txt dispatch.txt completed.txt'
OBSERVATION = re.compile(
    r"^observation_proc=/proc\n.*?(?=^work=\$\(mktemp -d\)\n)", re.MULTILINE | re.DOTALL
)
OBSERVATION_BOOT = """
emulator_pid=42
sdk="$work/sdk"
export PATH="$work/bin:$PATH"
observation_read_emulator_stat
observation_starttime=$observation_stat_starttime
ln -sf "$sdk/emulator/qemu/linux-x86_64/qemu-system-x86_64" "$observation_proc/$emulator_pid/exe"
observation_confirm_emulator
observation_boundary SETUP
"""
BOUNDARY_PREFIX = "loupe_ci_boundary "
FIXTURE_PRESSURE = "some avg10=0.00 avg60=1.23 avg300=4.56 total=9876\n"
FIXTURE_UPTIME = "56.07 897.65\n"


def write_dispatch_fixture(work, modes):
    (work / "modes.txt").write_text(modes, encoding="utf-8")
    (work / "adb").write_text(DISPATCH_ADB, encoding="utf-8")
    (work / "adb").chmod(0o700)


def emulator_stat(*, utime=120, stime=34, starttime=768):
    fields = ["0"] * 50
    fields[0] = "S"
    fields[11] = str(utime)
    fields[12] = str(stime)
    fields[19] = str(starttime)
    return "42 (private fake ) exe (\nwith spaces)) " + " ".join(fields) + "\n"


def write_observation_fixture(work):
    proc = work / "proc"
    (proc / "pressure").mkdir(parents=True)
    (proc / "42").mkdir()
    (proc / "uptime").write_text(FIXTURE_UPTIME, encoding="utf-8")
    (proc / "pressure/cpu").write_text(FIXTURE_PRESSURE, encoding="utf-8")
    (proc / "42/stat").write_text(emulator_stat(), encoding="utf-8")
    launcher = work / "sdk/emulator/emulator"
    qemu = launcher.parent / "qemu/linux-x86_64/qemu-system-x86_64"
    qemu.parent.mkdir(parents=True)
    for path in (launcher, qemu):
        path.touch(mode=0o700)
    (proc / "42/exe").symlink_to(launcher)
    (work / "bin").mkdir()
    getconf = work / "bin/getconf"
    getconf.write_text(
        '#!/usr/bin/env bash\n'
        'printf "%s\\n" "$1" >> getconf.txt\n'
        'case "$1" in _NPROCESSORS_ONLN) echo 4 ;; CLK_TCK) echo 100 ;; *) exit 1 ;; esac\n',
        encoding="utf-8",
    )
    getconf.chmod(0o700)


def boundary_lines(output):
    return [line for line in output.splitlines() if line.startswith(BOUNDARY_PREFIX)]


def mode_boundary(event, row, *, segment="before-camera", uptime="5607", ticks="154", pressure="9876"):
    mode, *option = row.split()
    key, value = option or ("none", "none")
    return (
        f"{BOUNDARY_PREFIX}event={event} segment={segment} "
        f"mode={mode} option_key={key} option_value={value} uptime_cs={uptime} "
        f"emulator_cpu_ticks={ticks} host_cpu_pressure_some_us={pressure}"
    )


SETUP_BOUNDARY = (
    f"{BOUNDARY_PREFIX}event=SETUP segment=before-camera setup_started_uptime_cs=5607 uptime_cs=5607 "
    "emulator_cpu_ticks=154 host_cpu_pressure_some_us=9876 host_online_cpus=4 clock_ticks_per_second=100"
)


def dispatch_command(segment, change="", observation=False):
    source = RUNNER.read_text(encoding="utf-8")
    runner = FUNCTION.search(source).group()
    setup = DISPATCH_SETUP
    if observation:
        observation_code = OBSERVATION.search(source).group()
        setup += observation_code.replace("observation_proc=/proc", 'observation_proc="$work/proc"', 1)
        setup += OBSERVATION_BOOT
    return [
        "bash", "-c", INVOKE + runner + "\n" + setup + change + DISPATCH_RUN,
        "instrumentation-dispatch-test", str(RUNNER.with_name("ci-android-mode-dispatch.bash")), segment,
    ]


class InstrumentationDispatchTests(unittest.TestCase):
    def run_dispatch(
        self, modes=DISPATCH_MODES, segment="all", change="", failing_mode="", result_code="-1"
    ):
        with tempfile.TemporaryDirectory(prefix="loupe-instrumentation-dispatch-") as directory:
            work = Path(directory)
            write_dispatch_fixture(work, modes)
            if segment != "all":
                write_observation_fixture(work)
            result = subprocess.run(
                dispatch_command(segment, change, observation=segment != "all"),
                cwd=work,
                input="outer stdin must be hidden too\n",
                text=True,
                capture_output=True,
                timeout=10,
                env={**os.environ, "FAILING_MODE": failing_mode, "RESULT_CODE": result_code},
            )
            files = {
                path.name: path.read_text(encoding="utf-8")
                for path in work.glob("*.txt")
            }
        return result, files

    def assert_complete(self, result, files, segment, rows):
        self.assertEqual(result.returncode, 0, (result.stdout, result.stderr))
        self.assertEqual(files["expected.txt"].splitlines(), rows)
        self.assertEqual(files["completed.txt"].splitlines(), rows)
        self.assertNotIn("fd3.txt", files)
        self.assertEqual(
            files["dispatched.txt"].splitlines(),
            [
                f"-e mode {fields[0]} -e width 400 -e font 1.0"
                + (f" -e {fields[1]} {fields[2]}" if len(fields) == 3 else "")
                + f" {COMPONENT}"
                for fields in (row.split() for row in rows)
            ],
        )
        self.assertIn(f"segment={segment} expected={len(rows)} completed={len(rows)}", result.stdout)

    def test_fake_adb_reads_stdin_and_seed_verify_stay_in_order(self):
        result, files = self.run_dispatch()
        self.assert_complete(result, files, "all", DISPATCH_ROWS)
        self.assertEqual(files["date-stdin.txt"], "")

    def test_existing_segment_boundary(self):
        for segment, rows in [
            ("before-camera", DISPATCH_ROWS[:1]),
            ("camera-onward", DISPATCH_ROWS[1:]),
        ]:
            with self.subTest(segment=segment):
                result, files = self.run_dispatch(segment=segment)
                self.assert_complete(result, files, segment, rows)

    def test_four_segments_cover_the_manifest_once_and_in_order(self):
        modes = MANIFEST.read_text(encoding="utf-8")
        rows = [" ".join(line.split()) for line in modes.splitlines()
                if line.strip() and not line.startswith("#")]
        starts = [0, rows.index("album-library libraryFixture true"), rows.index("camera-pilot-usb-launch"),
                  rows.index("sheets"), len(rows)]
        completed = []
        for i, segment in enumerate(("ranking", "sharing", "camera", "settings")):
            with self.subTest(segment=segment):
                expected = rows[starts[i]:starts[i + 1]]
                result, files = self.run_dispatch(modes, segment=segment)
                self.assert_complete(result, files, segment, expected)
                completed.extend(files["completed.txt"].splitlines())
                self.assertEqual(
                    boundary_lines(result.stdout),
                    [SETUP_BOUNDARY.replace("before-camera", segment)]
                    + [mode_boundary(event, row, segment=segment)
                       for row in expected for event in ("START", "END")],
                )
        self.assertEqual(completed, rows)

    def test_four_segments_reject_missing_duplicate_or_disordered_boundaries(self):
        for markers in ("album-library libraryFixture true", "sheets", "sheets\nsheets", "sheets\nalbum-library libraryFixture true"):
            modes = f"one\ncamera-pilot-usb-launch\n{markers}\n"
            result, _ = self.run_dispatch(modes, segment="ranking")
            self.assertNotEqual(result.returncode, 0)
        modes = MANIFEST.read_text()
        for boundary in ("album-library libraryFixture true", "camera-pilot-usb-launch", "sheets"):
            for count in (0, 2):
                changed = modes.replace(f"\n{boundary}\n", "\n" + (boundary + "\n") * count)
                result, _ = self.run_dispatch(changed, segment="settings")
                self.assertNotEqual(result.returncode, 0)

    def test_canonical_segments_keep_mode_order_options_and_boundary_scope(self):
        modes = MANIFEST.read_text(encoding="utf-8")
        rows = [" ".join(line.split()) for line in modes.splitlines() if line.strip() and not line.startswith("#")]
        split = rows.index("camera-pilot-usb-launch")
        result, files = self.run_dispatch(modes, segment="before-camera")
        self.assert_complete(result, files, "before-camera", rows[:split])
        self.assertEqual(files["getconf.txt"], "_NPROCESSORS_ONLN\nCLK_TCK\n")
        self.assertEqual(
            boundary_lines(result.stdout),
            [SETUP_BOUNDARY]
            + [mode_boundary(event, row) for row in rows[:split] for event in ("START", "END")],
        )
        result, files = self.run_dispatch(modes, segment="camera-onward")
        self.assert_complete(result, files, "camera-onward", rows[split:])
        self.assertEqual(files["getconf.txt"], "_NPROCESSORS_ONLN\nCLK_TCK\n")
        self.assertEqual(
            boundary_lines(result.stdout),
            [SETUP_BOUNDARY.replace("before-camera", "camera-onward")]
            + [
                mode_boundary(event, row, segment="camera-onward")
                for row in rows[split:]
                for event in ("START", "END")
            ],
        )
        result, files = self.run_dispatch(modes)
        self.assert_complete(result, files, "all", rows)
        self.assertEqual(boundary_lines(result.stdout), [])
        self.assertNotIn("getconf.txt", files)

    def test_separate_raw_test_reports_its_own_label_and_option(self):
        raw = (
            '\nrun_instrumentation raw-edit-full -e full true '
            'jp.nano.rawgallery.rawexperiment.test/jp.nano.rawgallery.RawEditInstrumentation\n'
        )
        result, _ = self.run_dispatch(segment="camera-onward", change=raw)
        self.assertEqual(result.returncode, 0, (result.stdout, result.stderr))
        self.assertEqual(
            boundary_lines(result.stdout)[1:3],
            [
                mode_boundary(event, "raw-edit-full full true", segment="camera-onward")
                for event in ("START", "END")
            ],
        )

    def test_returned_failures_end_the_boundary_and_keep_the_original_gate(self):
        for options, status, error in (
            ({"failing_mode": DISPATCH_ROWS[0]}, 7, "Instrumentation adb status: 7"),
            ({"result_code": "0"}, 1, f"{DISPATCH_ROWS[0]} did not report PASS."),
        ):
            with self.subTest(options=options):
                result, files = self.run_dispatch(segment="before-camera", **options)
                self.assertEqual(result.returncode, status)
                self.assertIn(error, result.stderr)
                self.assertEqual(files["completed.txt"], "")
                self.assertEqual(
                    boundary_lines(result.stdout),
                    [SETUP_BOUNDARY] + [mode_boundary(event, DISPATCH_ROWS[0]) for event in ("START", "END")],
                )

    def test_proc_gaps_replacements_invalid_fields_and_resets(self):
        missing = "unavailable"
        changes = (
            ("rm proc/uptime proc/pressure/cpu proc/42/stat\n", missing, missing, missing),
            (f"cat > proc/42/stat <<'STAT'\n{emulator_stat(starttime=769)}STAT\n", "5607", missing, "9876"),
            ('ln -sf "$work/sdk/emulator/emulator" proc/42/exe\n', "5607", missing, "9876"),
            ('ln -sf "$work/adb" proc/42/exe\n', "5607", missing, "9876"),
            (
                "printf 'private garbage\\n' > proc/uptime\n"
                "printf 'some avg10=0.00 avg60=0.00 avg300=0.00 total=private\\n' > proc/pressure/cpu\n"
                f"cat > proc/42/stat <<'STAT'\n{emulator_stat(utime='private')}STAT\n",
                missing, missing, missing,
            ),
            (
                "printf '56.08 0.00\\n' > proc/uptime\n"
                "printf 'some avg10=0.00 avg60=0.00 avg300=0.00 total=9877\\n' > proc/pressure/cpu\n"
                f"cat > proc/42/stat <<'STAT'\n{emulator_stat(utime=123)}STAT\n",
                "5608", "157", "9877",
            ),
            (
                "printf '0.00 0.00\\n' > proc/uptime\n"
                "printf 'some avg10=0.00 avg60=0.00 avg300=0.00 total=0\\n' > proc/pressure/cpu\n"
                f"cat > proc/42/stat <<'STAT'\n{emulator_stat(utime=0, stime=0)}STAT\n",
                missing, missing, missing,
            ),
        )
        for change, uptime, ticks, pressure in changes:
            with self.subTest(change=change):
                result, files = self.run_dispatch(segment="before-camera", change=change)
                self.assert_complete(result, files, "before-camera", DISPATCH_ROWS[:1])
                self.assertEqual(result.stderr, "")
                self.assertNotIn("private", result.stdout)
                self.assertEqual(
                    boundary_lines(result.stdout),
                    [SETUP_BOUNDARY] + [
                        mode_boundary(event, DISPATCH_ROWS[0], uptime=uptime, ticks=ticks, pressure=pressure)
                        for event in ("START", "END")
                    ],
                )

    def test_initial_zero_is_distinct_from_unavailable(self):
        with tempfile.TemporaryDirectory(prefix="loupe-instrumentation-zero-") as directory:
            work = Path(directory)
            write_dispatch_fixture(work, DISPATCH_MODES)
            write_observation_fixture(work)
            (work / "proc/uptime").write_text("0.00 0.00\n", encoding="utf-8")
            (work / "proc/pressure/cpu").write_text(FIXTURE_PRESSURE.replace("9876", "0"), encoding="utf-8")
            (work / "proc/42/stat").write_text(emulator_stat(utime=0, stime=0), encoding="utf-8")
            result = subprocess.run(
                dispatch_command("before-camera", observation=True),
                cwd=work, capture_output=True, text=True, timeout=10, check=True,
            )
            self.assertEqual(
                boundary_lines(result.stdout),
                [SETUP_BOUNDARY.replace("5607", "0").replace("154", "0").replace("9876", "0")]
                + [mode_boundary(event, DISPATCH_ROWS[0], uptime="0", ticks="0", pressure="0")
                   for event in ("START", "END")],
            )

    def test_interrupted_command_already_has_start_and_previous_end_on_stdout(self):
        rows = ["first", "second delay 1000", "third"]
        with tempfile.TemporaryDirectory(prefix="loupe-instrumentation-interrupt-") as directory:
            work = Path(directory)
            write_dispatch_fixture(work, "\n".join(rows + ["camera-pilot-usb-launch"]) + "\n")
            write_observation_fixture(work)
            with subprocess.Popen(
                dispatch_command("before-camera", observation=True),
                cwd=work, stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True,
                env={**os.environ, "BLOCKING_MODE": "second"},
            ) as process, selectors.DefaultSelector() as log:
                log.register(process.stdout, selectors.EVENT_READ)
                captured = bytearray()
                interrupted = mode_boundary("START", rows[1]).encode() + b"\n"
                deadline = time.monotonic() + 5
                try:
                    while interrupted not in captured and time.monotonic() < deadline:
                        if log.select(max(0, deadline - time.monotonic())):
                            chunk = os.read(process.stdout.fileno(), 65536)
                            if not chunk:
                                break
                            captured.extend(chunk)
                    self.assertIn(interrupted, captured)
                    while not (work / "blocked.txt").exists() and time.monotonic() < deadline:
                        time.sleep(0.01)
                    self.assertTrue((work / "blocked.txt").exists())
                    self.assertIsNone(process.poll())
                finally:
                    if process.poll() is None:
                        os.killpg(process.pid, signal.SIGTERM)
                    remaining, stderr = process.communicate(timeout=5)
                self.assertEqual(process.returncode, -signal.SIGTERM)
                self.assertEqual(stderr, b"")
                self.assertEqual(
                    boundary_lines((captured + remaining).decode()),
                    [SETUP_BOUNDARY, mode_boundary("START", rows[0]), mode_boundary("END", rows[0]),
                     mode_boundary("START", rows[1])],
                )
                self.assertEqual((work / "completed.txt").read_text(encoding="utf-8"), "first\n")
                self.assertFalse((work / "fd3.txt").exists())

    def test_empty_or_invalid_configuration_fails_before_any_mode(self):
        for modes, segment in [
            ("# comments only\n", "all"),
            ("one extra\n", "all"),
            ("one option value extra\n", "all"),
            ("--invalid\n", "all"),
            ("one mode other-mode\n", "all"),
            ("one key a;bad\n", "all"),
            ("one\n", "camera-onward"),
            ("camera-pilot-usb-launch\n", "before-camera"),
            ("one\ncamera-pilot-usb-launch extra\n", "before-camera"),
        ]:
            with self.subTest(modes=modes, segment=segment):
                result, files = self.run_dispatch(modes=modes, segment=segment)
                self.assertEqual(result.returncode, 1, (result.stdout, result.stderr))
                self.assertNotIn("dispatched.txt", files)
                self.assertNotIn("completed.txt", files)

    def test_early_eof_fails_after_one_pass(self):
        result, files = self.run_dispatch(change='head -n 1 expected.txt > dispatch.txt')
        self.assertEqual(result.returncode, 1)
        self.assertEqual(files["completed.txt"].splitlines(), DISPATCH_ROWS[:1])
        self.assertIn("segment=all expected=5 completed=1", result.stdout)
        self.assertIn("do not match the expected modes", result.stderr)

    def test_invalid_dispatch_row_does_not_start_another_mode(self):
        result, files = self.run_dispatch(
            change="sed '2s/$/ key value extra/' expected.txt > dispatch.txt"
        )
        self.assertEqual(result.returncode, 1)
        self.assertEqual(len(files["dispatched.txt"].splitlines()), 1)
        self.assertEqual(files["completed.txt"].splitlines(), DISPATCH_ROWS[:1])
        self.assertIn("segment=all expected=5 completed=1", result.stdout)
        self.assertIn("Invalid row in Android instrumentation dispatch list", result.stderr)

    def test_equal_counts_with_wrong_order_or_arguments_fail(self):
        for change in [
            "{ sed -n '2p' expected.txt; head -n 1 expected.txt; tail -n +3 expected.txt; } > dispatch.txt",
            "sed 's/verify-on/verify-off/' expected.txt > dispatch.txt",
        ]:
            with self.subTest(change=change):
                result, files = self.run_dispatch(change=change)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(len(files["completed.txt"].splitlines()), 5)
                self.assertIn("segment=all expected=5 completed=5", result.stdout)
                self.assertIn("do not match the expected modes", result.stderr)

    def test_failed_adb_invocation_cannot_be_recorded_as_completed(self):
        result, files = self.run_dispatch(failing_mode=DISPATCH_ROWS[1])
        self.assertEqual(result.returncode, 7)
        self.assertEqual(len(files["dispatched.txt"].splitlines()), 2)
        self.assertEqual(files["completed.txt"].splitlines(), DISPATCH_ROWS[:1])
        self.assertIn("segment=all expected=5 completed=1", result.stdout)
        self.assertIn("Instrumentation adb status: 7", result.stderr)


class MediaReadyTests(unittest.TestCase):
    def run_gate(self, generations, disk="", mounted="public:7,1 mounted ABCD-1234",
                 query="Row: 0 COUNT(_id)=0"):
        elapsed = [0]
        syncs = []
        def sleep(seconds):
            elapsed[0] += seconds

        def run(command, **kwargs):
            self.assertEqual(command[:4], ["adb", "-s", "emulator-5998", "shell"])
            self.assertLessEqual(kwargs["timeout"], 90)
            if command[4] == "sm":
                value = mounted(elapsed[0]) if callable(mounted) else mounted
            elif command[-1] == "wait_for_idle":
                syncs.append(elapsed[0])
                value = "Result: null"
            elif command[5] == "query":
                value = query
            else:
                volume = command[-1].split(":")[-1]
                self.assertIn(volume, ["external_primary", "abcd-1234", "abcd-5678"])
                generation = generations(elapsed[0], volume)
                value = "Result: Bundle[{android.intent.extra.INDEX=%s}]" % generation
            return subprocess.CompletedProcess(command, 0, value.encode())

        log = io.StringIO()
        with patch("ci_media_ready.subprocess.run", run), redirect_stdout(log):
            ready = ci_media_ready.wait_ready("adb", "emulator-5998", disk, lambda: elapsed[0], sleep)
        if ready and callable(mounted):
            self.assertEqual(syncs, [0, 1])
        if ready and not disk:
            self.assertEqual(syncs, [0])
        self.assertNotIn("abcd", log.getvalue().lower())
        self.assertNotIn("private", log.getvalue())
        return ready, elapsed[0]

    def test_replacement_volume_requires_new_probe(self):
        def mounted(t):
            return "public:7,1 mounted ABCD-" + ("5678" if t else "1234")
        self.assertEqual(self.run_gate(lambda t, v: 1, "public:7,1", mounted), (True, 4))

    def test_null_cursor_is_not_ready(self):
        self.assertEqual(self.run_gate(lambda t, v: 1, query="No result found."), (False, 90))

    def test_primary_changes_reset_window(self):
        self.assertEqual(self.run_gate(lambda t, v: min(t, 2)), (True, 5))

    def test_virtual_error_resets_window(self):
        def sample(t, volume):
            if t == 2 and volume == "abcd-1234":
                raise subprocess.CalledProcessError(1, "private")
            return 1
        self.assertEqual(self.run_gate(sample, "public:7,1"), (True, 6))

    def test_wrong_disk_or_invalid_response_or_busy_times_out(self):
        self.assertEqual(self.run_gate(lambda t, v: 1, "public:7,2"), (False, 90))
        self.assertEqual(self.run_gate(lambda t, v: "private"), (False, 90))
        self.assertEqual(self.run_gate(lambda t, v: t), (False, 90))


if __name__ == "__main__":
    unittest.main()
