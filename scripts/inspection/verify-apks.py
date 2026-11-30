#!/usr/bin/env python3
"""Require actual inspection APK identities, isolation, and matching approved signatures."""

import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
from xml.etree import ElementTree

ANDROID = "{http://schemas.android.com/apk/res/android}"
DAILY = "jp.nano.rawgallery"
TARGET = f"{DAILY}.healthcheck"
TEST = f"{TARGET}.test"
RUNNER = f"{DAILY}.inspection.IsolationInstrumentation"
CERTIFICATE = "fbd379f053574ef5f497e524b7828e4c388e88c14968acc11b8b39363167b678"
RESTRICTED = {
    "INTERNET",
    "READ_MEDIA_IMAGES",
    "READ_MEDIA_VIDEO",
    "READ_MEDIA_VISUAL_USER_SELECTED",
    "READ_EXTERNAL_STORAGE",
    "WRITE_EXTERNAL_STORAGE",
    "ACCESS_MEDIA_LOCATION",
    "MANAGE_EXTERNAL_STORAGE",
}
COMPONENTS = {"activity", "activity-alias", "provider", "service", "receiver"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def run(*args):
    return subprocess.check_output(args, text=True)


def verify_manifest(xml, package):
    root = ElementTree.fromstring(xml)
    require(root.get("package") == package, "Inspection package mismatch")
    require(
        all(
            not node.get(ANDROID + attribute)
            for node in root.iter()
            for attribute in ("sharedUserId", "sharedUserLabel", "process", "targetProcesses")
        ),
        "Inspection manifest declares an alternate process or shared UID",
    )
    require(
        all(
            node.get(ANDROID + attribute, "false") == "false"
            for node in root.iter()
            for attribute in ("isolatedProcess", "externalService")
        ),
        "Inspection manifest enables a separate service identity",
    )
    permissions = {
        node.get(ANDROID + "name")
        for node in root
        if node.tag.startswith("uses-permission")
    }
    require(
        not permissions.intersection(f"android.permission.{name}" for name in RESTRICTED),
        "Inspection manifest requests network or broad media access",
    )
    defined = {
        node.get(ANDROID + "name"): node.get(ANDROID + "protectionLevel")
        for node in root.findall("permission")
    }
    application = root.find("application")
    require(application is not None, "Inspection application absent")
    require(application.get(ANDROID + "debuggable") == "true", "Expected a debug APK")
    require(application.get(ANDROID + "allowBackup") == "false", "Inspection backup enabled")
    components = [node for node in application if node.tag in COMPONENTS]
    providers = {
        node.get(ANDROID + "name"): node.get(ANDROID + "authorities")
        for node in application.findall("provider")
    }
    instrumentations = root.findall("instrumentation")
    if package == TARGET:
        require(application.get(ANDROID + "name") == f"{DAILY}.DiagnosticApplication", "App class mismatch")
        require(not instrumentations, "Target APK contains instrumentation")
        require(
            len(application.findall("provider")) == 1
            and providers == {"androidx.startup.InitializationProvider": f"{TARGET}.androidx-startup"},
            "Unexpected inspection provider or authority",
        )
        dynamic_receiver_permission = f"{TARGET}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        level = defined.get(dynamic_receiver_permission, "")
        require(
            set(defined) == {dynamic_receiver_permission}
            and (level == "signature" or int(level, 0) == 2),
            "Unexpected inspection permission declaration",
        )
        own_permissions = {name for name in permissions if name.startswith(f"{DAILY}.")}
        require(own_permissions == set(defined), "Unexpected application-specific permission use")
        main = [node for node in components if node.get(ANDROID + "name") == f"{DAILY}.MainActivity"]
        require(
            len(main) == 1
            and main[0].tag == "activity"
            and main[0].get(ANDROID + "exported") == "false",
            "MainActivity class or visibility mismatch",
        )
        require(not application.findall("activity-alias"), "Unexpected inspection activity alias")
        for node in components:
            if node.tag == "activity":
                require(not node.findall("intent-filter"), "Inspection activity has an intent filter")
            exported = node.get(ANDROID + "exported")
            # ZXing's CaptureActivity has no filters and is private by default.
            if exported == "false" or (exported is None and node.tag == "activity"):
                continue
            permission = node.get(ANDROID + "permission")
            require(
                exported == "true"
                and (
                    (node.tag == "service" and permission == "android.permission.BIND_JOB_SERVICE")
                    or (
                        node.get(ANDROID + "name") == "androidx.profileinstaller.ProfileInstallReceiver"
                        and node.tag == "receiver"
                        and permission == "android.permission.DUMP"
                    )
                ),
                "Unexpected public inspection component",
            )
    else:
        require(not components and not permissions and not defined, "Inspection test exposes app components or permissions")
        require(
            application.get(ANDROID + "name") in (None, "android.app.Application"),
            "Unexpected inspection test application class",
        )
        require(
            len(instrumentations) == 1
            and instrumentations[0].get(ANDROID + "name") == RUNNER
            and instrumentations[0].get(ANDROID + "targetPackage") == TARGET,
            "Inspection instrumentation runner or target mismatch",
        )
    return {
        "package": package,
        "application_class": application.get(ANDROID + "name", "android.app.Application"),
        "debuggable": True,
        "provider_authorities": providers,
        "defined_permissions": defined,
        "requested_permissions": sorted(permissions),
        "explicit_processes": [],
        "shared_uid": False,
        "activities": [node.get(ANDROID + "name") for node in components if node.tag == "activity"],
        "runner": RUNNER if package == TEST else None,
        "instrumentation_target": TARGET if package == TEST else None,
    }


def main(sdk, output):
    analyzer = sdk / "cmdline-tools/latest/bin/apkanalyzer"
    signer = sdk / "build-tools/35.0.0/apksigner"
    apks = output / "build/app/outputs/apk"
    candidates = (
        (TARGET, apks / "debug/app-debug.apk", "inspection"),
        (TEST, apks / "androidTest/debug/app-debug-androidTest.apk", "inspection-test"),
    )
    results = {}
    for package, candidate, name in candidates:
        xml = run(analyzer, "manifest", "print", candidate)
        (output / f"{name}-manifest.xml").write_text(xml, encoding="utf-8")
        result = verify_manifest(xml, package)
        signers = re.findall(
            r"^Signer #\d+ certificate SHA-256 digest: (\w+)$",
            run(signer, "verify", "--print-certs", candidate),
            re.MULTILINE,
        )
        require(signers == [CERTIFICATE], "Inspection APK has a different or unapproved signer")
        digest = hashlib.sha256()
        with candidate.open("rb") as apk:
            for block in iter(lambda: apk.read(1024 * 1024), b""):
                digest.update(block)
        result["sha256"] = digest.hexdigest()
        result["certificate_sha256"] = CERTIFICATE
        results[f"{name}.apk"] = result

    for _, candidate, name in candidates:
        shutil.copyfile(candidate, output / f"{name}.apk")
    summary = json.dumps(results, indent=2) + "\n"
    (output / "verified-apks.json").write_text(summary, encoding="utf-8")
    print(summary, end="")


if __name__ == "__main__":
    try:
        main(*map(Path, sys.argv[1:]))
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"Inspection APK verification failed: {error}")
