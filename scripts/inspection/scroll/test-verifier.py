#!/usr/bin/env python3
import importlib.util
import json
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from xml.etree import ElementTree as ET
from zipfile import ZipFile

spec = importlib.util.spec_from_file_location("scroll_verifier", Path(__file__).with_name("verify-apks.py"))
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)
profile_spec = importlib.util.spec_from_file_location(
    "scroll_profile", Path(__file__).with_name("profile-source.py"))
profile = importlib.util.module_from_spec(profile_spec)
profile_spec.loader.exec_module(profile)
A = verify.ANDROID
PROFILE_DIR = Path(__file__).resolve().parent


def app_manifest():
    root = ET.Element("manifest", {"package": verify.APP, A + "versionCode": "297",
                                   A + "versionName": "0.31.133"})
    for name in (verify.BOOT_PERMISSION, verify.DYNAMIC_PERMISSION):
        ET.SubElement(root, "uses-permission", {A + "name": name})
    ET.SubElement(root, "permission", {A + "name": verify.DYNAMIC_PERMISSION,
                                      A + "protectionLevel": "signature"})
    app = ET.SubElement(root, "application", {A + "name": verify.NAMESPACE + ".DiagnosticApplication",
                                             A + "allowBackup": "false", A + "debuggable": "true"})
    for kind, name in sorted(verify.PRIVATE_COMPONENTS):
        component = ET.SubElement(app, kind, {A + "name": name, A + "exported": "false"})
        if kind == "provider":
            component.set(A + "authorities", verify.APP + ".androidx-startup")
            for initializer in sorted(verify.STARTUP_INITIALIZERS):
                ET.SubElement(component, "meta-data", {A + "name": initializer,
                                                       A + "value": "androidx.startup"})
    for name in sorted(verify.SYSTEM_JOBS):
        ET.SubElement(app, "service", {A + "name": name, A + "exported": "true",
                                       A + "permission": "android.permission.BIND_JOB_SERVICE"})
    return root


def test_manifest():
    root = ET.Element("manifest", {"package": verify.TEST})
    ET.SubElement(root, "application", {A + "allowBackup": "false", A + "debuggable": "true"})
    ET.SubElement(root, "instrumentation", {A + "name": verify.RUNNER,
                                           A + "targetPackage": verify.APP})
    ET.SubElement(root, "instrumentation", {A + "name": verify.FOREIGN_RUNNER,
                                           A + "targetPackage": verify.TEST})
    return root


class ProfileVerifierChecks(unittest.TestCase):
    def test_accepts_both_profile_roles(self):
        for root, package in ((app_manifest(), verify.APP), (test_manifest(), verify.TEST)):
            self.assertEqual(verify.verify_manifest(ET.tostring(root), package)["package"], package)

    def test_rejects_wrong_ids(self):
        for package in ("jp.nano.rawgallery", "jp.nano.rawgallery.healthcheck"):
            app = app_manifest()
            app.set("package", package)
            with self.assertRaises(ValueError):
                verify.verify_manifest(ET.tostring(app), verify.APP)
        test = test_manifest()
        test.find("instrumentation").set(A + "targetPackage", "jp.nano.rawgallery")
        with self.assertRaises(ValueError):
            verify.verify_manifest(ET.tostring(test), verify.TEST)

    def test_requires_exact_foreign_runner_and_target(self):
        for attribute, value in (("name", verify.RUNNER), ("targetPackage", verify.APP)):
            root = test_manifest()
            root.findall("instrumentation")[1].set(A + attribute, value)
            with self.subTest(attribute=attribute), self.assertRaises(ValueError):
                verify.verify_manifest(ET.tostring(root), verify.TEST)
        root = test_manifest()
        first = root.find("instrumentation")
        root.remove(first)
        root.append(first)
        with self.assertRaises(ValueError):
            verify.verify_manifest(ET.tostring(root), verify.TEST)
        root = test_manifest()
        ET.SubElement(root, "instrumentation", {A + "name": "other.Runner", A + "targetPackage": verify.TEST})
        with self.assertRaises(ValueError):
            verify.verify_manifest(ET.tostring(root), verify.TEST)
        root = test_manifest()
        ET.SubElement(ET.SubElement(root, "queries"), "package", {A + "name": verify.APP})
        with self.assertRaises(ValueError):
            verify.verify_manifest(ET.tostring(root), verify.TEST)

    def test_foreign_sentinel_transitions(self):
        sources = PROFILE_DIR / "instrumentation/java/jp/nano/rawgallery/scrollmeasure/sentinel"
        with TemporaryDirectory() as classes:
            subprocess.run(["javac", "-d", classes, str(sources / "ForeignSentinelTransitions.java"),
                            str(PROFILE_DIR / "ForeignSentinelHostChecks.java")], check=True)
            subprocess.run(["java", "-cp", classes,
                            "jp.nano.rawgallery.scrollmeasure.sentinel.ForeignSentinelHostChecks"], check=True)

    def test_rejects_permissions_and_exposure(self):
        for permission in ("INTERNET", "READ_MEDIA_IMAGES", "ACCESS_MEDIA_LOCATION",
                           "MANAGE_EXTERNAL_STORAGE", "READ_MEDIA_VISUAL_USER_SELECTED"):
            root = app_manifest()
            ET.SubElement(root, "uses-permission", {A + "name": "android.permission." + permission})
            with self.subTest(permission=permission), self.assertRaises(ValueError):
                verify.verify_manifest(ET.tostring(root), verify.APP)

        for tag, name, value in (
            ("activity", "exported", "true"),
            ("provider", "grantUriPermissions", "true"),
            ("application", "allowBackup", "true"),
        ):
            root = app_manifest()
            root.find("application" if tag == "application" else "application/" + tag).set(A + name, value)
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                verify.verify_manifest(ET.tostring(root), verify.APP)
        root = app_manifest()
        job = next(s for s in root.findall("application/service") if s.get(A + "exported") == "true")
        job.attrib.pop(A + "permission")
        with self.assertRaises(ValueError):
            verify.verify_manifest(ET.tostring(root), verify.APP)

    def test_requires_exact_role_and_source_asset(self):
        oid = "a" * 40
        original = {"profile": "owned-scroll-preflight", "source": verify.SOURCE,
                    "tree": verify.TREE, "role": "app", "profile_tree": oid}
        with TemporaryDirectory() as directory:
            apk = Path(directory, "checked.apk")
            with ZipFile(apk, "w") as output:
                output.writestr(verify.IDENTITY, json.dumps(original))
            self.assertEqual(verify.verify_identity(apk, "app", oid), original)
            with self.assertRaises(ValueError):
                verify.verify_identity(apk, "test", oid)
            with self.assertRaises(ValueError):
                verify.verify_identity(apk, "app", "b" * 40)
            with ZipFile(apk, "w") as output:
                output.writestr(verify.IDENTITY, json.dumps({**original, "source": "0" * 40}))
            with self.assertRaises(ValueError):
                verify.verify_identity(apk, "app", oid)


class ProfileTreeChecks(unittest.TestCase):
    def setUp(self):
        directory = self.enterContext(TemporaryDirectory())
        self.root = Path(directory).resolve()
        self.profile = self.root / profile.PROFILE
        self.profile.mkdir(parents=True)
        self.assertions = self.profile / "Assertions.java"
        self.assertions.write_text("class Assertions { boolean checked = true; }\n")
        self.product_input = self.root / "gradlew"
        self.product_input.write_text("#!/bin/sh\nexit 0\n")
        (self.root / ".gitignore").write_text("*.ignored.java\n")
        self.git("init", "-q", "--template=")
        self.commit_fixture()

    def git(self, *args):
        return subprocess.check_output(["git", "-C", str(self.root), *args], stderr=subprocess.STDOUT)

    def commit_fixture(self):
        self.git("add", ".")
        self.git("-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                 "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null",
                 "commit", "-qm", "Test profile")

    def test_captures_only_the_committed_profile(self):
        oid, files = profile.check_profile(self.profile)
        self.assertEqual(oid, self.git("rev-parse", f"HEAD:{profile.PROFILE}").decode().strip())
        self.assertEqual(list(map(str, files)), [self.assertions.name])
        self.assertEqual(next(iter(files.values()))[0], self.assertions.read_bytes())

    def test_rejects_changed_assertion_even_assumed_unchanged(self):
        self.git("update-index", "--assume-unchanged", str(self.assertions.relative_to(self.root)))
        self.assertions.write_text("class Assertions { boolean checked = false; }\n")
        with self.assertRaises(ValueError):
            profile.check_profile(self.profile)

    def test_rejects_untracked_and_ignored_java(self):
        for name in ("Injected.java", "Injected.ignored.java"):
            path = self.profile / name
            path.write_text("class Injected {}\n")
            with self.subTest(name=name), self.assertRaises(ValueError):
                profile.check_profile(self.profile)
            path.unlink()

    def test_rejects_a_committed_symlink(self):
        (self.profile / "Escape.java").symlink_to("../../../Outside.java")
        self.commit_fixture()
        with self.assertRaises(ValueError):
            profile.check_profile(self.profile)

    def test_accepts_product_index_without_hidden_entries(self):
        profile.check_product_index(self.root)

    def test_rejects_product_index_flags_even_when_status_is_clean(self):
        for flag in ("assume-unchanged", "skip-worktree"):
            with self.subTest(flag=flag):
                self.git("update-index", "--" + flag, "--", self.product_input.name)
                self.product_input.write_text("#!/bin/sh\nexit 1\n")
                self.assertEqual(self.git("status", "--porcelain"), b"")
                with self.assertRaisesRegex(ValueError, "assume-unchanged or skip-worktree"):
                    profile.check_product_index(self.root)
                self.git("update-index", "--no-" + flag, "--", self.product_input.name)
                self.product_input.write_text("#!/bin/sh\nexit 0\n")


if __name__ == "__main__":
    unittest.main()
