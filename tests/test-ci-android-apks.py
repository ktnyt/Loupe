"""Run the CI download gate against a local stand-in for GitHub Actions."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
APKS = (
    "app/build/outputs/apk/debug/app-debug.apk",
    "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
    "raw-experiment/build/outputs/apk/debug/raw-experiment-debug.apk",
    "raw-experiment/build/outputs/apk/androidTest/debug/raw-experiment-debug-androidTest.apk",
    "app/build/outputs/apk/release/app-release.apk",
)


class VerificationArtifacts(unittest.TestCase):
    def test_download_gate(self):
        for condition in ("temporary", "outage", "forbidden", "ok", "failure", "cancelled", "api-error", "wrong-source",
                          "missing", "tampered", "incomplete-list", "wrong-checkout", "extra", "mixed", "no-upload"):
            with self.subTest(condition=condition), tempfile.TemporaryDirectory() as tmp:
                self.run_gate(Path(tmp), condition)

    def run_gate(self, work, condition):
        sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        gh = work / "gh"
        gh.write_text("""#!/bin/bash
set -eu
if [[ $1 == api ]]; then
  [[ $2 == 'repos/sample/app/actions/runs/42/jobs?filter=latest' ]] || exit 2
  echo api >> "$WORK/calls"
  [[ $CONDITION != api-error ]] || exit 1
  if [[ $CONDITION == forbidden ]]; then echo 'gh: Forbidden (HTTP 403)' >&2; exit 1; fi
  if [[ $CONDITION == outage || ( $CONDITION == temporary && ! -e "$WORK/retry" ) ]]; then
    touch "$WORK/retry"
    echo 'gh: Server Error (HTTP 502)' >&2
    exit 1
  fi
  if [[ ! -e "$WORK/wait" ]]; then
    touch "$WORK/wait"
    echo '{"jobs":[{"name":"verify-build / build","status":"in_progress","steps":[]}]}'
  else
    cat "$WORK/jobs.json"
  fi | jq -r "$4"
else
  [[ "$*" == "run download 42 --repo sample/app --name loupe-$STAGE-42-1 --dir $WORK/apks/$STAGE" ]] || exit 2
  touch "$WORK/downloaded"
fi
""")
        # A copied job is reported under attempt 2, but its step uploaded attempt 1.
        status = "success" if condition in ("extra", "mixed", "no-upload") else "in_progress"
        if condition in ("failure", "cancelled"):
            status = condition
        upload = {"name": "Upload debug APKs attempt 1", "conclusion": "success"}
        job = {"name": "verify-build / build", "run_attempt": 2,
               "status": status, "steps": [] if condition == "no-upload" else [upload]}
        (work / "jobs.json").write_text(json.dumps({"jobs": [job]}))
        gh.chmod(0o755)
        sleep = work / "sleep"
        sleep.write_text("#!/bin/bash\nexit 0\n")
        sleep.chmod(0o755)
        stage = "extra" if condition in ("mixed", "extra") else "debug"
        root = work / "apks" / stage
        if stage == "extra":
            (root.parent / "debug").mkdir(parents=True)
            (root.parent / "debug" / "attempt").write_text("2" if condition == "mixed" else "1")
        manifest = []
        for name in (APKS[:2] if stage == "debug" else APKS[2:]):
            target = root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(name.encode())
            manifest.append(f"{hashlib.sha256(name.encode()).hexdigest()}  {name}\n")
        if condition == "missing":
            target.unlink()
        elif condition == "tampered":
            target.write_bytes(b"modified")
        elif condition == "incomplete-list":
            manifest.pop()
        (root / "verification-apks.sha256").write_text("".join(manifest))
        (root / "verification-source.sha").write_text("invalid" if condition == "wrong-source" else sha)
        env = dict(os.environ, PATH=f"{work}:{os.environ['PATH']}", CONDITION=condition,
                   WORK=str(work), STAGE=stage, GITHUB_RUN_ID="42", GITHUB_REPOSITORY="sample/app",
                   GITHUB_SHA="invalid" if condition == "wrong-checkout" else sha)
        result = subprocess.run(["bash", "tests/ci-android-apks.bash", str(root.parent), stage], cwd=ROOT,
                                env=env, capture_output=True, timeout=10)
        self.assertEqual(result.returncode == 0, condition in ("ok", "extra", "temporary"), result)
        calls = {"outage": 4, "temporary": 3, "forbidden": 1, "api-error": 1}
        if condition in calls:
            self.assertEqual(len((work / "calls").read_text().splitlines()), calls[condition])
        self.assertEqual((work / "downloaded").exists(),
                         condition not in ("outage", "forbidden", "failure", "cancelled", "api-error", "wrong-checkout", "mixed", "no-upload"))


if __name__ == "__main__":
    unittest.main()
