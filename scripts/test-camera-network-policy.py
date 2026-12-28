#!/usr/bin/env python3
"""Keep USB/SD import without wireless discovery or cleartext exceptions."""

from pathlib import Path
import unittest
import xml.etree.ElementTree as ET


SOURCE = Path(__file__).resolve().parents[1] / "app/src/main"
ANDROID = "{http://schemas.android.com/apk/res/android}"


class CameraNetworkPolicyTest(unittest.TestCase):
    def test_gallery_contract(self):
        root = ET.parse(SOURCE / "AndroidManifest.xml").getroot()
        permissions = {p.get(ANDROID + "name").split(".")[-1] for p in root.findall("uses-permission")}
        self.assertFalse({p for p in permissions if "BLUETOOTH" in p or "WIFI" in p})
        self.assertFalse(permissions & {"CAMERA", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION"})
        self.assertTrue({"INTERNET", "CHANGE_NETWORK_STATE", "FOREGROUND_SERVICE_CONNECTED_DEVICE"} <= permissions)
        names = {p.get(ANDROID + "name", "").split(".")[-1] for p in root.findall("application/*")}
        self.assertTrue({"UsbAttachEntry", "ImportService", "CameraImportActivity",
                         "NanoBananaSettingsActivity", "E2SyncActivity"} <= names)
        self.assertFalse(names & {"CameraBleActivity", "CameraQrScanActivity", "Ep7WifiActivity",
                                  "RawEditActivity", "TagActivity"})

    def test_no_cleartext_exceptions(self):
        application = ET.parse(SOURCE / "AndroidManifest.xml").getroot().find("application")
        self.assertIsNotNone(application)
        self.assertEqual(application.get(ANDROID + "usesCleartextTraffic"), "false")
        self.assertEqual(
            application.get(ANDROID + "networkSecurityConfig"), "@xml/network_security_config"
        )
        config = ET.parse(SOURCE / "res/xml/network_security_config.xml").getroot()
        base = config.find("base-config")
        self.assertIsNotNone(base)
        self.assertEqual(base.get("cleartextTrafficPermitted"), "false")
        self.assertFalse(config.findall('.//*[@cleartextTrafficPermitted="true"]'))


if __name__ == "__main__":
    unittest.main()
