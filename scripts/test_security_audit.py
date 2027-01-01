#!/usr/bin/env python3
"""Self-test for scripts/security_audit.py: each check must flag a deliberately insecure fixture."""
from __future__ import annotations

import importlib.util
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

SPEC = importlib.util.spec_from_file_location("security_audit", Path(__file__).with_name("security_audit.py"))
audit_module = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(audit_module)

INSECURE_MANIFEST = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application android:allowBackup="true" android:usesCleartextTraffic="true" android:debuggable="true"
        android:networkSecurityConfig="@xml/network_security_config">
        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
        <receiver android:name=".OpenReceiver" android:exported="true" />
        <service android:name=".ImplicitService">
            <intent-filter><action android:name="com.example.BIND" /></intent-filter>
        </service>
    </application>
</manifest>
"""

INSECURE_NSC = """<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
    <base-config cleartextTrafficPermitted="true">
        <trust-anchors><certificates src="user" /></trust-anchors>
    </base-config>
</network-security-config>
"""

INSECURE_CODE = """package x
val digest = java.security.MessageDigest.getInstance("MD5")
val url = "http://api.example.com/v1"
fun web(v: android.webkit.WebView) { v.settings.javaScriptEnabled = true }
"""


class SecurityAuditTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.write("app/src/main/AndroidManifest.xml", INSECURE_MANIFEST)
        self.write("app/src/main/res/xml/network_security_config.xml", INSECURE_NSC)
        self.write("app/src/main/kotlin/x/Insecure.kt", INSECURE_CODE)
        self.write("app/release.jks", "binary")
        self.write("app/src/main/res/raw/key.txt", "-----BEGIN " + "PRIVATE KEY-----\nMII\n")
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True)
        subprocess.run(["git", "add", "-A"], cwd=self.root, check=True)
        self.audit = audit_module.Audit(self.root)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def write(self, path: str, text: str) -> None:
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(textwrap.dedent(text), encoding="utf-8")

    def findings(self, section: str) -> list[str]:
        return [f for f in self.audit.findings if f.startswith(f"[{section}]")]

    def test_manifest_hardening(self) -> None:
        audit_module.check_application_manifest(self.audit)
        joined = "\n".join(self.findings("manifest"))
        self.assertIn("usesCleartextTraffic", joined)
        self.assertIn("allowBackup", joined)
        self.assertIn("debuggable", joined)
        self.assertIn("dataExtractionRules", joined)
        network = "\n".join(self.findings("network"))
        self.assertIn("permits cleartext", network)
        self.assertIn("user-installed CAs", network)

    def test_exported_components(self) -> None:
        audit_module.check_exported(self.audit, None)
        joined = "\n".join(self.findings("exported"))
        self.assertIn(".OpenReceiver", joined)
        self.assertIn(".ImplicitService", joined)
        self.assertNotIn(".MainActivity", joined)

    def test_insecure_code(self) -> None:
        audit_module.check_code(self.audit)
        joined = "\n".join(self.findings("code"))
        self.assertIn("weak", joined)
        self.assertIn("cleartext URL", joined)
        self.assertIn("JavaScript", joined)

    def test_room_engine_review_is_bound_to_exact_source(self) -> None:
        engine = audit_module.ROOM_ENGINE
        source = (Path(__file__).resolve().parent.parent / engine).read_text(encoding="utf-8")
        self.write(engine, source)
        subprocess.run(["git", "add", engine], cwd=self.root, check=True)
        audit_module.check_code(self.audit)
        self.assertFalse(any(engine in finding for finding in self.findings("code")))
        self.write(engine, source.replace("setAllowFileAccess(false)", "setAllowFileAccess(true)"))
        audit_module.check_code(self.audit)
        self.assertTrue(any(engine in finding and "JavaScript enabled" in finding for finding in self.findings("code")))

    def test_committed_secrets(self) -> None:
        audit_module.check_secrets(self.audit)
        joined = "\n".join(self.findings("secrets"))
        self.assertIn("release.jks", joined)
        self.assertIn("private key", joined)

    def test_flag_secure(self) -> None:
        audit_module.check_flag_secure(self.audit)
        self.assertEqual(len(audit_module.FLAG_SECURE_REQUIRED), len(self.findings("flag-secure")))


if __name__ == "__main__":
    unittest.main()
