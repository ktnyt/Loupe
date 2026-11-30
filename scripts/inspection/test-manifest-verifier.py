#!/usr/bin/env python3
"""Check the actual isolated manifests and exercise rejected changes in memory."""

import importlib.util
from pathlib import Path
import sys
from xml.etree import ElementTree

spec = importlib.util.spec_from_file_location(
    "verify_apks", Path(__file__).with_name("verify-apks.py")
)
verifier = importlib.util.module_from_spec(spec)
spec.loader.exec_module(verifier)


def rejected(xml, label, mutate, message):
    root = ElementTree.fromstring(xml)
    mutate(root)
    try:
        verifier.verify_manifest(ElementTree.tostring(root), verifier.TARGET)
    except ValueError as error:
        if message in str(error):
            print(f"PASS rejected {label}")
            return
        raise
    raise AssertionError(f"Accepted {label}")


def main(output):
    app = (output / "inspection-manifest.xml").read_bytes()
    test = (output / "inspection-test-manifest.xml").read_bytes()
    verifier.verify_manifest(app, verifier.TARGET)
    verifier.verify_manifest(test, verifier.TEST)
    print("PASS reviewed app and test manifests")

    android = verifier.ANDROID
    rejected(
        app,
        "added READ_MEDIA_AUDIO permission",
        lambda root: ElementTree.SubElement(
            root, "uses-permission", {android + "name": "android.permission.READ_MEDIA_AUDIO"}
        ),
        "requested inspection permissions",
    )
    rejected(
        app,
        "startup provider grantUriPermissions",
        lambda root: root.find("application/provider").set(android + "grantUriPermissions", "true"),
        "startup provider authority or attributes",
    )
    path = {android + "pathPrefix": "/shared"}
    for child, attributes in (
        ("grant-uri-permission", path),
        ("path-permission", {**path, android + "readPermission": "android.permission.DUMP"}),
    ):
        rejected(
            app,
            f"startup provider {child}",
            lambda root: ElementTree.SubElement(root.find("application/provider"), child, attributes),
            "startup provider child or URI grant",
        )
    rejected(
        app,
        "added BIND_JOB_SERVICE component",
        lambda root: ElementTree.SubElement(
            root.find("application"),
            "service",
            {
                android + "name": "jp.nano.rawgallery.UnreviewedJob",
                android + "exported": "true",
                android + "permission": verifier.JOB_PERMISSION,
            },
        ),
        "inspection components or visibility",
    )


if __name__ == "__main__":
    main(Path(sys.argv[1]))
