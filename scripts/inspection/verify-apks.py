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
DYNAMIC_RECEIVER_PERMISSION = f"{TARGET}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
STARTUP = "androidx.startup.InitializationProvider"
STARTUP_INITIALIZERS = {
    "androidx.emoji2.text.EmojiCompatInitializer",
    "androidx.lifecycle.ProcessLifecycleInitializer",
    "androidx.profileinstaller.ProfileInstallerInitializer",
}
EXPECTED_PERMISSIONS = {
    f"android.permission.{name}": {}
    for name in (
        "CAMERA",
        "ACCESS_NETWORK_STATE",
        "ACCESS_WIFI_STATE",
        "CHANGE_WIFI_STATE",
        "CHANGE_NETWORK_STATE",
        "BLUETOOTH_CONNECT",
        "ACCESS_FINE_LOCATION",
        "ACCESS_COARSE_LOCATION",
        "RECEIVE_BOOT_COMPLETED",
        "WAKE_LOCK",
        "FOREGROUND_SERVICE",
        "FOREGROUND_SERVICE_CONNECTED_DEVICE",
        "FOREGROUND_SERVICE_DATA_SYNC",
        "POST_NOTIFICATIONS",
    )
}
EXPECTED_PERMISSIONS.update({
    "android.permission.BLUETOOTH": {ANDROID + "maxSdkVersion": "30"},
    "android.permission.BLUETOOTH_ADMIN": {ANDROID + "maxSdkVersion": "30"},
    "android.permission.BLUETOOTH_SCAN": {ANDROID + "usesPermissionFlags": "0x10000"},
    "android.permission.NEARBY_WIFI_DEVICES": {ANDROID + "usesPermissionFlags": "0x10000"},
    DYNAMIC_RECEIVER_PERMISSION: {},
})
ACTIVITIES = {
    f"{DAILY}.{name}"
    for name in (
        "MainActivity", "VideoActivity", "camera.CameraAttachActivity", "CameraBleActivity",
        "CameraQrScanActivity", "Ep7WifiActivity", "PhotoStorageActivity",
        "PhotoStorageInventoryActivity", "CameraImportActivity", "RawEditActivity",
        "DashboardActivity", "NanoBananaSettingsActivity", "E2SyncActivity", "TagActivity",
    )
} | {"com.journeyapps.barcodescanner.CaptureActivity"}
PRIVATE_SERVICES = {
    f"{DAILY}.{name}"
    for name in (
        "camera.ImportService", "camera.CameraDifferentialService", "PhotoMoveService",
        "StagedPhotoTransferService", "NanoBananaService",
    )
} | {"com.google.android.datatransport.runtime.backends.TransportBackendDiscovery"}
PRIVATE_RECEIVERS = {
    f"{DAILY}.{name}"
    for name in ("StagedPhotoTransfer$DestinationMounted", "E2SyncJob$AfterUpdate", "ShareHistoryReceiver")
} | {"com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver"}
JOB_PERMISSION = "android.permission.BIND_JOB_SERVICE"
EXPECTED_COMPONENTS = {
    **{("activity", name): ("false", None) for name in ACTIVITIES},
    **{("service", name): ("false", None) for name in PRIVATE_SERVICES},
    **{("receiver", name): ("false", None) for name in PRIVATE_RECEIVERS},
    **{
        ("service", f"{DAILY}.{name}"): ("true", JOB_PERMISSION)
        for name in ("StagedPhotoTransferJob", "E2SyncJob", "PreviewPreparationJob", "GalleryIndexJob")
    },
    (
        "service",
        "com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService",
    ): ("false", JOB_PERMISSION),
    ("receiver", "androidx.profileinstaller.ProfileInstallReceiver"): ("true", "android.permission.DUMP"),
    ("provider", STARTUP): ("false", None),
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
    permissions = [node for node in root if node.tag.startswith("uses-permission")]
    expected_permissions = EXPECTED_PERMISSIONS if package == TARGET else {}
    requested = {}
    for node in permissions:
        attributes = dict(node.attrib)
        name = attributes.pop(ANDROID + "name", None)
        require(node.tag == "uses-permission" and name not in requested, "Unexpected permission entry")
        requested[name] = attributes
    require(
        requested == expected_permissions,
        "Unexpected requested inspection permissions",
    )
    declarations = [node for node in root if node.tag.startswith("permission")]
    defined = {
        node.get(ANDROID + "name"): node.get(ANDROID + "protectionLevel")
        for node in declarations
    }
    applications = root.findall("application")
    require(len(applications) == 1, "Expected one inspection application")
    application = applications[0]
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
            len(declarations) == 1
            and declarations[0].tag == "permission"
            and set(declarations[0].attrib) == {ANDROID + "name", ANDROID + "protectionLevel"}
            and set(defined) == {DYNAMIC_RECEIVER_PERMISSION},
            "Unexpected inspection permission declaration",
        )
        level = defined[DYNAMIC_RECEIVER_PERMISSION]
        require(level == "signature" or int(level, 0) == 2, "Expected signature-only permission")
        verify_components(components)
        startup = application.find("provider")
        require(
            startup.attrib
            == {
                ANDROID + "name": STARTUP,
                ANDROID + "authorities": f"{TARGET}.androidx-startup",
                ANDROID + "exported": "false",
            },
            "Unexpected startup provider authority or attributes",
        )
        require(
            len(startup) == len(STARTUP_INITIALIZERS)
            and {child.get(ANDROID + "name") for child in startup} == STARTUP_INITIALIZERS
            and all(
                child.tag == "meta-data"
                and child.attrib
                == {ANDROID + "name": child.get(ANDROID + "name"), ANDROID + "value": "androidx.startup"}
                and len(child) == 0
                for child in startup
            ),
            "Unexpected startup provider child or URI grant",
        )
    else:
        require(not components and not declarations, "Inspection test exposes app components or permissions")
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
        "requested_permissions": sorted(requested),
        "explicit_processes": [],
        "shared_uid": False,
        "activities": [node.get(ANDROID + "name") for node in components if node.tag == "activity"],
        "runner": RUNNER if package == TEST else None,
        "instrumentation_target": TARGET if package == TEST else None,
    }


def verify_components(components):
    actual = {}
    for node in components:
        filters = node.findall("intent-filter")
        require(node.tag != "activity" or not filters, "Inspection activity has an intent filter")
        exported = node.get(ANDROID + "exported")
        # ZXing's CaptureActivity has no filters and is private by default.
        if exported is None and not filters and node.tag in {"activity", "service", "receiver"}:
            exported = "false"
        identity = (node.tag, node.get(ANDROID + "name"))
        require(identity not in actual, "Duplicate inspection component")
        actual[identity] = (exported, node.get(ANDROID + "permission"))
    require(actual == EXPECTED_COMPONENTS, "Unexpected inspection components or visibility")


def main(sdk, output, version_receipt=None):
    expected_version = (
        json.loads(version_receipt.read_text(encoding="utf-8")) if version_receipt else None
    )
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
        if package == TARGET and expected_version is not None:
            manifest = ElementTree.fromstring(xml)
            actual_version = {
                "version_code": int(manifest.get(ANDROID + "versionCode", "0")),
                "version_name": manifest.get(ANDROID + "versionName"),
            }
            require(actual_version == expected_version, "Inspection app APK version mismatch")
            result.update(actual_version)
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
