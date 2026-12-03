import contextlib
import importlib.util
import io
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

PROGRESS = Path(__file__).resolve().parents[1] / 'scripts/issue-progress.py'
spec = importlib.util.spec_from_file_location('progress', PROGRESS)
p = importlib.util.module_from_spec(spec)
spec.loader.exec_module(p)


def event(status, attempt=1, at='2026-10-25T10:00:00+09:00'):
    return dict(run='test', phase='install', attempt=attempt, status=status, at=at)


class ProgressTest(unittest.TestCase):
    def test_duplicate_and_missing_start(self):
        with self.assertRaises(ValueError):
            p.validate([], event('complete'))
        with self.assertRaises(ValueError):
            p.validate([event('start')], event('start'))
        with self.assertRaises(ValueError):
            p.validate([event('start'), event('complete')], event('complete'))

    def test_retry_after_failure(self):
        history = [event('start'), event('fail')]
        p.validate(history, event('start', 2))
        p.validate(history + [event('start', 2)], event('complete', 2))

    def test_report_elapsed_and_unfinished(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            self.assertTrue(p.report([event('start'), event('complete', at='2026-10-25T10:01:30+09:00')], 'test'))
        self.assertEqual(json.loads(output.getvalue())['elapsed_seconds'], 90)
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertFalse(p.report([event('start')], 'test'))
            self.assertFalse(p.report([], 'missing'))
            self.assertTrue(p.report([event('skip')], 'test'))

    def test_new_phases_record_and_report(self):
        for phase in ('design', 'baseline-test', 'claude-design', 'ui-review',
                      'cold-review', 'security-review', 'delivery'):
            with self.subTest(phase=phase):
                args = ['progress', 'record', '--issue', '18', '--run', 'test',
                        '--phase', phase, '--status', 'start', '--note', 'test', '--dry-run']
                output = io.StringIO()
                with patch('sys.argv', args), contextlib.redirect_stdout(output):
                    self.assertEqual(p.main(), 0)
                line = next(line for line in output.getvalue().splitlines()
                            if line.startswith('<!-- ' + p.MARKER))
                start = json.loads(line[len('<!-- ' + p.MARKER):-4])
                self.assertEqual(start['phase'], phase)
                end = dict(start, status='complete')
                p.validate([start], end)
                output = io.StringIO()
                with contextlib.redirect_stdout(output):
                    self.assertTrue(p.report([start, end], 'test'))
                self.assertEqual(json.loads(output.getvalue())['status'], 'complete')

    def test_post_and_read_back(self):
        saved = {}
        def api(path, payload=None):
            if payload:
                saved['body'] = payload['body']
                return {'id': 123}
            if path.endswith('/comments/123'):
                return {'body': saved['body'], 'html_url': 'https://example.test/comment/123'}
            return {'number': 42}
        args = ['progress', 'record', '--issue', '42', '--run', 'test', '--phase', 'install', '--status', 'start', '--note', 'test']
        with patch('sys.argv', args), patch.object(p, 'api', side_effect=api) as mock_api, patch.object(p, 'events', return_value=[]), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(p.main(), 0)
        self.assertEqual(mock_api.call_count, 3)
        self.assertIn('loupe-progress:v1', saved['body'])
        self.assertIn('+09:00', saved['body'])

    def test_then_requires_verified_start(self):
        base = ['progress', 'record', '--issue', '42', '--run', 'test',
                '--phase', 'install', '--status', 'start', '--note', 'test']
        command = ['fixture-command', '--literal']
        for failure in ('request', 'post', 'readback', 'mismatch', None):
            saved = {}
            order = []
            output = io.StringIO()

            def api(path, payload=None):
                if failure == 'request':
                    raise ValueError('request failed')
                if payload:
                    if failure == 'post':
                        raise ValueError('post failed')
                    saved['body'] = payload['body']
                    return {'id': 123}
                if path.endswith('/comments/123'):
                    if failure == 'readback':
                        raise ValueError('readback failed')
                    order.append('verified')
                    return {'body': 'mismatch' if failure == 'mismatch' else saved['body'],
                            'html_url': 'https://example.test/123'}
                return {'number': 42}

            def execvp(program, argv):
                self.assertEqual(order, ['verified'])
                self.assertEqual(program, command[0])
                self.assertEqual(argv, command)
                self.assertEqual(output.getvalue(), 'https://example.test/123\n')
                raise SystemExit(7)

            with (self.subTest(failure=failure),
                  patch('sys.argv', base + ['--then', *command]),
                  patch.object(p, 'api', side_effect=api),
                  patch.object(p, 'events', return_value=[]),
                  patch.object(os, 'execvp', side_effect=execvp) as execute,
                  patch.object(signal, 'signal'),
                  contextlib.redirect_stdout(output)):
                if failure:
                    with self.assertRaises(ValueError):
                        p.main()
                    execute.assert_not_called()
                else:
                    with self.assertRaises(SystemExit) as error:
                        p.main()
                    self.assertEqual(error.exception.code, 7)
                    execute.assert_called_once_with(command[0], command)

    def test_then_rejects_invalid_or_non_start_records(self):
        for phase, status, extra in [
            ('baseline', 'start', []),
            ('install', 'complete', []),
            ('install', 'start', ['--dry-run']),
            ('install', 'start', None),
        ]:
            args = ['progress', 'record', '--issue', '42', '--run', 'test',
                    '--phase', phase, '--status', status, '--note', 'test']
            args += ['--then'] if extra is None else [*extra, '--then', 'fixture-command']
            with (self.subTest(phase=phase, status=status, extra=extra),
                  patch('sys.argv', args),
                  patch.object(p, 'api') as api,
                  patch.object(os, 'execvp') as execute,
                  contextlib.redirect_stderr(io.StringIO())):
                with self.assertRaises(SystemExit) as error:
                    p.main()
                self.assertEqual(error.exception.code, 2)
                api.assert_not_called()
                execute.assert_not_called()


FAKE_GH = """\
import json
import pathlib
import sys

root = pathlib.Path(__file__).parent
saved = root / 'posted.json'
issue = 'repos/ktnyt/Loupe/issues/42'
match sys.argv[1:]:
    case ['api', path] if path == issue:
        print(json.dumps({'number': 42}))
    case ['api', '--paginate', '--slurp', path] if path == issue + '/comments?per_page=100':
        print('[]')
    case ['api', path, '--method', 'POST', '--input', '-'] if path == issue + '/comments':
        saved.write_text(json.dumps(json.load(sys.stdin)))
        print('{"id":123}')
    case ['api', 'repos/ktnyt/Loupe/issues/comments/123']:
        verified = json.loads(saved.read_text())
        verified['html_url'] = 'https://example.test/123'
        (root / 'verified').touch()
        print(json.dumps(verified))
    case _:
        raise SystemExit('unexpected fixture API request')
"""

SIGNAL_HELPER = """\
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time

root = Path(__file__).parent
assert (root / 'verified').exists()
received = None

def interrupted(signum, frame):
    global received
    received = signum

signal.signal(signal.SIGINT, interrupted)
signal.signal(signal.SIGTERM, interrupted)
# A red regression cannot leave a permanent process. The owned child self-terminates.
child = subprocess.Popen(
    [sys.executable, '-c',
     'import pathlib, sys, time; time.sleep(5); pathlib.Path(sys.argv[1]).touch()',
     str(root / 'child-expired')],
    start_new_session=True, stdin=subprocess.DEVNULL,
    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
)
assert os.getsid(child.pid) == child.pid
ready = root / 'starting'
ready.write_text(json.dumps({'helper': os.getpid(), 'child': child.pid}))
ready.replace(root / 'ready')
while received is None and child.poll() is None:
    time.sleep(0.01)
if received is None:
    raise SystemExit('fixture child timed out before cleanup')
child.terminate()
child_exit = child.wait(timeout=3)
(root / 'reaped').write_text(json.dumps({'child': child.pid, 'exit': child_exit}))
signal.signal(received, signal.SIG_DFL)
os.kill(os.getpid(), received)
"""


@unittest.skipUnless(os.name == 'posix', 'requires POSIX process signals')
class ProgressProcessTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        fake_gh = self.root / 'gh'
        fake_gh.write_text('#!/bin/sh\nexec "$PROGRESS_TEST_PYTHON" "$PROGRESS_TEST_GH" "$@"\n')
        fake_gh.chmod(0o700)
        gh_script = self.root / 'fake-gh.py'
        gh_script.write_text(FAKE_GH)
        self.env = {
            'PATH': str(self.root),
            'PROGRESS_TEST_PYTHON': sys.executable,
            'PROGRESS_TEST_GH': str(gh_script),
            'PYTHONDONTWRITEBYTECODE': '1',
            'PYTHONNOUSERSITE': '1',
            'PYTHONUTF8': '1',
        }
        self.record = [sys.executable, str(PROGRESS), 'record', '--issue', '42', '--run', 'test',
                       '--phase', 'install', '--status', 'start', '--note', 'test', '--then']

    def test_then_passes_command_exit_status(self):
        fixture = self.root / 'fixture-exit'
        fixture.write_text('#!/bin/sh\nexit 7\n')
        fixture.chmod(0o700)
        result = subprocess.run(
            [*self.record, fixture.name],
            env=self.env, capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(result.returncode, 7, result.stderr)
        self.assertEqual(result.stdout, 'https://example.test/123\n')

    def test_then_restores_default_sigpipe(self):
        result = subprocess.run(
            [*self.record, '/bin/sh', '-c', 'kill -s PIPE "$$"; exit 7'],
            env=self.env, capture_output=True, text=True, timeout=10,
        )
        self.assertEqual(result.returncode, -signal.SIGPIPE, result.stderr)
        self.assertEqual(result.stdout, 'https://example.test/123\n')

    def test_sigint_reaches_cleanup_helper(self):
        self.assert_signal_reaches_cleanup_helper(signal.SIGINT)

    def test_sigterm_reaches_cleanup_helper(self):
        self.assert_signal_reaches_cleanup_helper(signal.SIGTERM)

    def assert_signal_reaches_cleanup_helper(self, signum):
        helper = self.root / 'helper.py'
        helper.write_text(SIGNAL_HELPER)
        stdout = self.root / 'stdout'
        stderr = self.root / 'stderr'
        ready = self.root / 'ready'
        reaped = self.root / 'reaped'
        expired = self.root / 'child-expired'
        with stdout.open('w') as out, stderr.open('w') as err:
            cli = subprocess.Popen([*self.record, sys.executable, str(helper)],
                                   env=self.env, stdout=out, stderr=err)
            try:
                deadline = time.monotonic() + 8
                while not ready.exists() and cli.poll() is None and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue(ready.exists(), stderr.read_text())
                pids = json.loads(ready.read_text())
                verified_stdout = stdout.read_text()
                cli.send_signal(signum)
                result = cli.wait(timeout=4)
                same_pid = pids['helper'] == cli.pid
                cleaned_before_exit = reaped.exists()
                evidence = (f'{signum.name}: same_pid={same_pid} '
                            f'cleaned_before_exit={cleaned_before_exit} exit={result}')
                self.assertTrue(same_pid and cleaned_before_exit, evidence)
                self.assertEqual(result, -signum, evidence)
                self.assertEqual(verified_stdout, 'https://example.test/123\n')
                self.assertEqual(json.loads(reaped.read_text()),
                                 {'child': pids['child'], 'exit': -signal.SIGTERM})
                self.assertFalse(expired.exists(), evidence)
            finally:
                if cli.poll() is None:
                    cli.kill()
                    cli.wait(timeout=3)
                # On a broken wrapper, let only its self-terminating fixture age out.
                deadline = time.monotonic() + 6
                while (ready.exists() and not (reaped.exists() or expired.exists())
                       and time.monotonic() < deadline):
                    time.sleep(0.01)


if __name__ == '__main__':
    unittest.main()
