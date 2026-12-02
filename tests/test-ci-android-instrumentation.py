#!/usr/bin/env python3
"""Exercise the CI runner's dispatch and result gates without booting an emulator."""

import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest


RUNNER = Path(__file__).resolve().with_name("ci-android-instrumentation.sh")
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

    def test_canonical_mode_results(self):
        for mode, stream in (
            ("camera-history-migration", HISTORY),
            ("confidence-store", CONFIDENCE),
            ("camera-ledger", LEDGER),
            ("camera-ledger-teardown", TEARDOWN),
        ):
            with self.subTest(mode=mode):
                self.check_result(mode, stream + PASS_CODE)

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
[[ "$3" != "${FAILING_MODE:-}" ]] || exit 7
printf 'INSTRUMENTATION_RESULT: stream=PASS host dispatch\nINSTRUMENTATION_CODE: -1\n'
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


class InstrumentationDispatchTests(unittest.TestCase):
    def run_dispatch(self, modes=DISPATCH_MODES, segment="all", change="", failing_mode=""):
        with tempfile.TemporaryDirectory(prefix="loupe-instrumentation-dispatch-") as directory:
            work = Path(directory)
            (work / "modes.txt").write_text(modes, encoding="utf-8")
            (work / "adb").write_text(DISPATCH_ADB, encoding="utf-8")
            (work / "adb").chmod(0o700)
            runner = FUNCTION.search(RUNNER.read_text(encoding="utf-8")).group()
            helper = RUNNER.with_name("ci-android-mode-dispatch.bash")
            result = subprocess.run(
                [
                    "bash", "-c", INVOKE + runner + """
source "$1"
prepare_android_modes "$2" modes.txt expected.txt
cp expected.txt dispatch.txt
""" + change + '\nrun_android_modes "$2" expected.txt dispatch.txt completed.txt',
                    "instrumentation-dispatch-test", str(helper), segment,
                ],
                cwd=work,
                input="outer stdin must be hidden too\n",
                text=True,
                capture_output=True,
                timeout=10,
                env={**os.environ, "FAILING_MODE": failing_mode},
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


if __name__ == "__main__":
    unittest.main()
