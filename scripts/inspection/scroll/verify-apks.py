#!/usr/bin/env python3
"""Check the owned-media preflight profile against the signed binary APKs."""

import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
from xml.etree import ElementTree
from zipfile import BadZipFile, ZipFile

ANDROID = "{http://schemas.android.com/apk/res/android}"
NAMESPACE = "jp.nano.rawgallery"
APP = NAMESPACE + ".scrollmeasure"
TEST = APP + ".test"
RUNNER = NAMESPACE + ".ScrollMediaPreflight"
FOREIGN_RUNNER = TEST.removesuffix(".test") + ".sentinel.ForeignMediaSentinel"
DYNAMIC_PERMISSION = APP + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
BOOT_PERMISSION = "android.permission.RECEIVE_BOOT_COMPLETED"
SOURCE = "7cc3868a14fe966469dcf1413b12d2046eabb8c0"
TREE = "28064d50690f30d568d1879069657f8480485646"
CERTIFICATE = "fbd379f053574ef5f497e524b7828e4c388e88c14968acc11b8b39363167b678"
IDENTITY = "assets/scroll-preflight-source.json"
STARTUP = "androidx.startup.InitializationProvider"
STARTUP_INITIALIZERS = {
    "androidx.emoji2.text.EmojiCompatInitializer",
    "androidx.lifecycle.ProcessLifecycleInitializer",
    "androidx.profileinstaller.ProfileInstallerInitializer",
}
SYSTEM_JOBS = {
    NAMESPACE + "." + name
    for name in ("GalleryIndexJob", "PreviewPreparationJob", "E2SyncJob", "StagedPhotoTransferJob")
}
PRIVATE_COMPONENTS = {
    ("activity", NAMESPACE + "." + name)
    for name in (
        "MainActivity", "VideoActivity", "camera.CameraAttachActivity", "CameraBleActivity",
        "CameraQrScanActivity", "Ep7WifiActivity", "PhotoStorageActivity",
        "PhotoStorageInventoryActivity", "CameraImportActivity", "RawEditActivity",
        "DashboardActivity", "NanoBananaSettingsActivity", "E2SyncActivity", "TagActivity",
    )
} | {
    ("service", NAMESPACE + "." + name)
    for name in (
        "camera.ImportService", "camera.CameraDifferentialService", "PhotoMoveService",
        "StagedPhotoTransferService", "NanoBananaService",
    )
} | {
    ("activity", "com.journeyapps.barcodescanner.CaptureActivity"),
    ("service", "com.google.android.datatransport.runtime.backends.TransportBackendDiscovery"),
    ("service", "com.google.android.datatransport.runtime.scheduling.jobscheduling.JobInfoSchedulerService"),
    ("receiver", "com.google.android.datatransport.runtime.scheduling.jobscheduling.AlarmManagerSchedulerBroadcastReceiver"),
    ("receiver", NAMESPACE + ".ShareHistoryReceiver"),
    ("provider", STARTUP),
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def attr(node, name):
    return node.get(ANDROID + name)


def run(*args):
    return subprocess.check_output(args, text=True)


def verify_manifest(xml, package):
    root = ElementTree.fromstring(xml)
    require(root.tag == "manifest" and root.get("package") == package, "Wrong package")
    for item in root.iter():
        require(
            not any(attr(item, key) for key in ("sharedUserId", "sharedUserLabel", "process", "targetProcesses")),
            "Unexpected process or shared UID",
        )
        require(
            all(attr(item, key) in (None, "false") for key in (
                "isolatedProcess", "externalService", "grantUriPermissions", "forceUriPermissions",
                "requestLegacyExternalStorage", "preserveLegacyExternalStorage",
            ))
            and item.tag not in {"grant-uri-permission", "path-permission", "activity-alias"},
            "Unexpected component or URI access",
        )

    permissions = [node for node in root if node.tag.startswith("uses-permission")]
    expected_permissions = {BOOT_PERMISSION, DYNAMIC_PERMISSION} if package == APP else set()
    require(
        len(permissions) == len(expected_permissions)
        and all(node.tag == "uses-permission" and set(node.attrib) == {ANDROID + "name"}
                for node in permissions)
        and {attr(node, "name") for node in permissions} == expected_permissions,
        "Unexpected permission",
    )
    require(not root.findall("permission-tree") and not root.findall("permission-group"),
            "Unexpected permission variant")
    declared = root.findall("permission")
    if package == APP:
        require(
            len(declared) == 1
            and declared[0].attrib in (
                {ANDROID + "name": DYNAMIC_PERMISSION, ANDROID + "protectionLevel": "signature"},
                {ANDROID + "name": DYNAMIC_PERMISSION, ANDROID + "protectionLevel": "2"},
                {ANDROID + "name": DYNAMIC_PERMISSION, ANDROID + "protectionLevel": "0x2"},
            ),
            "Unexpected permission declaration",
        )
    else:
        require(not declared, "Unexpected test permission declaration")

    applications = root.findall("application")
    require(len(applications) == 1, "Expected one application")
    app = applications[0]
    require(attr(app, "debuggable") == "true" and attr(app, "allowBackup") == "false",
            "Expected a non-backup debug APK")
    components = [
        node for node in app if node.tag in {"activity", "service", "receiver", "provider"}
    ]
    seen = set()
    exported = set()
    for component in components:
        kind, name = component.tag, attr(component, "name")
        key = (kind, name)
        require(name and key not in seen and package == APP, "Unexpected component")
        seen.add(key)
        require(not component.findall("intent-filter"), "Unexpected component intent filter")
        if attr(component, "exported") == "true":
            require(kind == "service" and name in SYSTEM_JOBS
                    and attr(component, "permission") == "android.permission.BIND_JOB_SERVICE",
                    "Unexpected exported component")
            exported.add(name)
        else:
            require(attr(component, "exported") in (None, "false"), "Invalid component visibility")
        if kind == "provider":
            require(name == STARTUP and attr(component, "exported") == "false"
                    and attr(component, "authorities") == APP + ".androidx-startup"
                    and len(component) == len(STARTUP_INITIALIZERS)
                    and {attr(child, "name") for child in component} == STARTUP_INITIALIZERS
                    and all(child.tag == "meta-data" and not list(child)
                            and child.attrib == {ANDROID + "name": attr(child, "name"),
                                                 ANDROID + "value": "androidx.startup"}
                            for child in component),
                    "Unexpected provider or authority")
    instrumentation = root.findall("instrumentation")
    if package == APP:
        require(attr(app, "name") == NAMESPACE + ".DiagnosticApplication", "Wrong application")
        require(attr(root, "versionCode") == "297" and attr(root, "versionName") == "0.31.133",
                "Wrong pinned version")
        require(not instrumentation and exported == SYSTEM_JOBS
                and seen == PRIVATE_COMPONENTS | {("service", name) for name in SYSTEM_JOBS},
                "Unexpected profile components")
    else:
        require(attr(app, "name") in (None, "android.app.Application"), "Wrong test application")
        require(not root.findall("queries"), "Unexpected test package visibility")
        require([(attr(node, "name"), attr(node, "targetPackage")) for node in instrumentation]
                == [(RUNNER, APP), (FOREIGN_RUNNER, TEST)], "Wrong instrumentation")
    return {
        "package": package,
        "requested_permissions": sorted(expected_permissions),
        "exported_system_jobs": sorted(exported),
        "version_code": attr(root, "versionCode"),
        "version_name": attr(root, "versionName"),
        "runner": RUNNER if package == TEST else None,
        "foreign_runner": FOREIGN_RUNNER if package == TEST else None,
    }


def verify_identity(apk, role, profile_tree):
    require(re.fullmatch(r"[a-f0-9]{40}", profile_tree), "Invalid expected profile tree")
    with ZipFile(apk) as bundle:
        entries = [entry for entry in bundle.infolist() if entry.filename == IDENTITY]
        require(len(entries) == 1 and 0 < entries[0].file_size <= 256, "Unexpected source asset")
        data = json.loads(bundle.read(entries[0]))
    require(data == {"profile": "owned-scroll-preflight", "profile_tree": profile_tree,
                     "source": SOURCE, "tree": TREE, "role": role},
            "Source asset mismatch")
    return data


def main(sdk, output, profile_tree):
    analyzer = sdk / "cmdline-tools/latest/bin/apkanalyzer"
    signer = sdk / "build-tools/35.0.0/apksigner"
    results = {}
    candidates = (
        (APP, "app", "debug/app-debug.apk", "scroll-preflight.apk"),
        (TEST, "test", "androidTest/debug/app-debug-androidTest.apk", "scroll-preflight-test.apk"),
    )
    for package, role, target, name in candidates:
        apk = output / name
        require(not apk.exists(), "Output directory already contains a candidate")
        shutil.copyfile(output / "build/app/outputs/apk" / target, apk)
        xml = run(analyzer, "manifest", "print", apk)
        receipt = verify_manifest(xml, package)
        receipt.update(verify_identity(apk, role, profile_tree))
        certificates = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]+)$",
                                  run(signer, "verify", "--print-certs", apk), re.MULTILINE)
        require(certificates == [CERTIFICATE], "Wrong APK signature")
        with apk.open("rb") as stream:
            receipt["sha256"] = hashlib.file_digest(stream, "sha256").hexdigest()
        receipt["certificate_sha256"] = CERTIFICATE
        (output / (name + ".manifest.xml")).write_text(xml, encoding="utf-8")
        results[name] = receipt
    report = json.dumps(results, indent=2) + "\n"
    (output / "verified-apks.json").write_text(report, encoding="utf-8")
    print(report, end="")


if __name__ == "__main__":
    try:
        sdk, output, profile_tree = sys.argv[1:]
        main(Path(sdk), Path(output), profile_tree)
    except (OSError, ValueError, BadZipFile, ElementTree.ParseError, subprocess.CalledProcessError) as error:
        sys.exit(f"Owned-media preflight APK verification failed: {error}")
