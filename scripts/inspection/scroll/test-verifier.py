#!/usr/bin/env python3
import importlib.util
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from xml.etree import ElementTree as ET
from zipfile import ZipFile

spec = importlib.util.spec_from_file_location("scroll_verifier", Path(__file__).with_name("verify-apks.py"))
verify = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verify)
A = verify.ANDROID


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
        original = {"profile": "owned-scroll-preflight", "source": verify.SOURCE,
                    "tree": verify.TREE, "role": "app"}
        with TemporaryDirectory() as directory:
            apk = Path(directory, "checked.apk")
            with ZipFile(apk, "w") as output:
                output.writestr(verify.IDENTITY, json.dumps(original))
            self.assertEqual(verify.verify_identity(apk, "app"), original)
            with self.assertRaises(ValueError):
                verify.verify_identity(apk, "test")
            with ZipFile(apk, "w") as output:
                output.writestr(verify.IDENTITY, json.dumps({**original, "source": "0" * 40}))
            with self.assertRaises(ValueError):
                verify.verify_identity(apk, "app")


if __name__ == "__main__":
    unittest.main()
