import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile


SCRIPT = Path(__file__).with_name("analyze-recovery.py")
PATH = "storage://external_primary/Pictures/CameraSync/%E7%A7%98%E5%AF%86.jpg"
DEST = "content://media/external_primary/images/media/23"
MOVE = "content://media/external/file/23"
SHA = "a" * 64


def selection(key):
    return {"digest": hashlib.sha256(key.encode()).hexdigest()}


class RecoveryTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.snapshot = Path(folder.name) / "snapshot.zip"
        self.output = Path(folder.name) / "private.jsonl"
        self.tables = {
            "selections": [selection("old"), selection("present")],
            "history": [{"archive_key": "old"}, {"archive_key": "unknown"}],
            "photos": [dict(archive_key="present", path=PATH, size=12, modified=4,
                            uri="content://media/external/file/55")],
            "local": [dict(archive_key="old", location=PATH + "\n12:4", move_uri=MOVE,
                           media_version="staged-birth\n" + DEST + "\nepoch\n9")],
            "aliases": [dict(source_location="other", target_uri=DEST,
                             target_path="external_primary:Pictures/CameraSync/秘密.jpg",
                             target_pin=json.dumps(dict(volume="external_primary",
                                                        epoch="epoch", added=9)),
                             bytes=12, sha=SHA)],
            "contents": [dict(dest_uri=DEST, stored_sha=SHA, stored_bytes=12)],
        }

    def invoke(self, *args, check=True):
        with zipfile.ZipFile(self.snapshot, "w") as snapshot:
            for name, entries in self.tables.items():
                snapshot.writestr(name + ".jsonl", "".join(
                    json.dumps(entry, ensure_ascii=False) + "\n" for entry in entries))
        return subprocess.run([sys.executable, SCRIPT, self.snapshot, *args],
                              capture_output=True, text=True, check=check)

    def test_counts_and_private_output(self):
        result = self.invoke("--candidates", self.output)
        report = json.loads(result.stdout)
        self.assertEqual(report["selections"]["matched"], 1)
        self.assertEqual(report["selections"]["missing"], 1)
        self.assertEqual(report["selections"]["same_modified"], 1)
        self.assertEqual(report["history"]["missing"], 2)
        self.assertEqual(report["history"]["no_evidence"], 1)
        self.assertEqual(report["history"]["with_expected_sha"], 1)
        for secret in (PATH, "present", SHA, "content://", selection("old")["digest"]):
            self.assertNotIn(secret, result.stdout + result.stderr)
        self.assertEqual(self.output.stat().st_mode & 0o777, 0o600)
        private = self.output.read_text()
        self.assertEqual(json.loads(private)["expected_sha"], SHA)
        self.assertNotEqual(self.invoke("--candidates", self.output, check=False).returncode, 0)
        self.assertEqual(self.output.read_text(), private)

    def test_modified_and_wrong_size(self):
        self.tables["photos"][0]["modified"] = 12
        report = json.loads(self.invoke().stdout)
        self.assertEqual(report["selections"]["changed_modified"], 1)
        self.tables["photos"][0]["size"] = 21
        self.assertEqual(json.loads(self.invoke().stdout)["selections"]["no_evidence"], 1)
        self.assertFalse(self.output.exists())

    def test_duplicate_photo_or_competing_key(self):
        for table in ("photos", "local"):
            with self.subTest(table=table):
                self.tables[table].append(dict(self.tables[table][0], archive_key="unknown"))
                report = json.loads(self.invoke().stdout)
                self.assertEqual(report["selections"]["ambiguous"], 1)
                self.tables[table].pop()

    def test_aliases_for_same_move(self):
        aliases = self.tables["aliases"]
        aliases.append(dict(aliases[0], source_location="alternate"))
        self.assertEqual(json.loads(self.invoke().stdout)["history"]["with_expected_sha"], 1)
        aliases[1]["sha"] = "b" * 64 if SHA != "b" * 64 else "a" * 64
        self.assertEqual(json.loads(self.invoke().stdout)["history"]["with_expected_sha"], 0)

    def test_untrusted_receipts(self):
        for table, field, value in (
                ("aliases", "target_pin", None), ("aliases", "target_path", None),
                ("aliases", "bytes", 13), ("aliases", "sha", "bad"),
                ("contents", "stored_sha", "b" * 64), ("local", "move_uri", MOVE + "1"),
                ("local", "media_version", "staged-birth\n" + DEST + "\nepoch\n19")):
            with self.subTest(field=field):
                row = self.tables[table][0]
                original = row[field]
                row[field] = value
                self.assertEqual(json.loads(self.invoke().stdout)["history"]["with_expected_sha"], 0)
                row[field] = original

    def test_incomplete_snapshot_fails_without_printing_identifiers(self):
        del self.tables["contents"]
        result = self.invoke("--candidates", self.output, check=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(self.output.exists())
        self.assertNotIn(PATH, result.stderr)


if __name__ == "__main__":
    unittest.main()
