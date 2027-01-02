#!/usr/bin/env python3
"""Phase 189 static security audit.

Runs from the repository root (or any sub-directory) and fails with exit code 1 on any finding:

  1. Verify-No-Secrets-In-Logs (scripts/verify_no_secrets_in_logs.sh).
  2. Application manifest hardening: cleartext traffic off, backups off, network security config and data
     extraction rules declared, no hard-coded debuggable/testOnly.
  3. Network security config: no cleartext anywhere, user CAs trusted only under <debug-overrides>.
  4. Backup / device-transfer rules exclude every app-private domain.
  5. Exported components: every exported activity/service/receiver/provider in every source manifest (and in the
     merged release manifest when --merged-manifest is given) is protected by a permission, or is the launcher.
  6. FLAG_SECURE on the screens the spec marks sensitive (view-once viewer, recovery-key reveal, window controller).
  7. Insecure code patterns in production Kotlin (trust-all TLS, weak ciphers/digests, WebView JS bridges,
     world-readable files, cleartext URLs).
  8. Committed secrets: keystores, private keys, cloud API keys.
  9. Android lint SARIF reports (when present): zero security-category findings.

Usage: scripts/security_audit.py [--merged-manifest PATH] [--sarif-glob GLOB] [--skip-logs]
"""
from __future__ import annotations

import argparse
import glob
import hashlib
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ANDROID = "{http://schemas.android.com/apk/res/android}"
COMPONENTS = ("activity", "activity-alias", "service", "receiver", "provider")

# Exported components that are safe without android:permission. Each entry needs a reason.
EXPORTED_ALLOWLIST = {
    # Existing account entry point for explicit share, link and shortcut intents.
    "com.aether.app.MainActivity": "account share and link handler",
    ".MainActivity": "account share and link handler",
    # UnifiedPush (phase 073): distributors are arbitrary user-chosen apps, so no permission can guard these. The
    # connector authenticates the distributor by its registration token and payloads are RFC 8291 Web Push
    # ciphertext that only triggers a sync wake-up (no message content).
    "org.unifiedpush.android.connector.internal.MessagingReceiverImpl": "UnifiedPush distributor callback",
    "org.unifiedpush.android.connector.internal.RaiseToForegroundService": "UnifiedPush distributor callback",
}

# Screens that must set FLAG_SECURE (master prompt §1 law 5; phases 055, 103, 174).
FLAG_SECURE_REQUIRED = (
    "core/crypto/src/main/kotlin/com/aether/core/crypto/secure/SecureWindowController.kt",
    "feature/chat/src/main/kotlin/com/aether/feature/chat/conversation/ViewOnceViewer.kt",
    "feature/settings/src/main/kotlin/com/aether/feature/settings/backup/BackupScreen.kt",
)

INSECURE_CODE = [
    (re.compile(r"ALLOW_ALL_HOSTNAME_VERIFIER|HostnameVerifier\s*\{\s*_\s*,\s*_\s*->\s*true"), "hostname verification disabled"),
    (re.compile(r"object\s*:\s*X509TrustManager"), "custom X509TrustManager (trust-all risk)"),
    (re.compile(r'getInstance\(\s*"(MD5|SHA-?1|DES|DESede|RC4|AES/ECB[^"]*|AES)"'), "weak or ECB-default cipher/digest"),
    (re.compile(r"javaScriptEnabled\s*=\s*true|setJavaScriptEnabled\(\s*true"), "WebView JavaScript enabled"),
    (re.compile(r"addJavascriptInterface\("), "WebView JavaScript bridge"),
    (re.compile(r"MODE_WORLD_(READABLE|WRITEABLE)"), "world-accessible file mode"),
    (re.compile(r'"http://[^"\s$]+'), "cleartext URL literal"),
    (re.compile(r"setHostnameVerifier\(|sslSocketFactory\([^)]*TrustAll", re.IGNORECASE), "TLS validation override"),
]

# Reviewed exceptions to one INSECURE_CODE rule each, by exact file. Each entry needs a reason.
CODE_ALLOWLIST = {
    # Stricter than the default, not looser: a self-hosted gateway has a self-signed certificate, and this trust
    # manager accepts exactly the one public key in its connection code (ServerCodeTest rejects any other).
    (
        "core/network/src/main/kotlin/com/aether/core/network/server/PinnedServerTls.kt",
        "custom X509TrustManager (trust-all risk)",
    ): "public key pinning for a self-hosted gateway",
}

# The room's WebRTC/Opus runtime requires JS. Pin the *complete* isolated client instead of
# exempting a path from the JS rule. Any edit requires renewed review of its bundled-asset
# allowlist, HTTPS POST restriction, CSP and exact-origin message port. No Java bridge is allowed.
ROOM_ENGINE = "app/src/main/java/com/aether/app/RoomEngine.java"
ROOM_ENGINE_SHA256 = "56e75f5a97074b737394864f67509c8b13cef1312680cb6b2485737ae15c4bb1"

SECRET_PATTERNS = [
    (re.compile(r"-----BEGIN (RSA |EC |DSA |OPENSSH |ENCRYPTED )?PRIVATE KEY-----"), "private key"),
    (re.compile(r"AKIA[0-9A-Z]{16}"), "AWS access key id"),
    (re.compile(r"AIza[0-9A-Za-z_\-]{35}"), "Google API key"),
    (re.compile(r"xox[abprs]-[0-9A-Za-z\-]{10,}"), "Slack token"),
    (re.compile(r"gh[pousr]_[0-9A-Za-z]{36}"), "GitHub token"),
    (re.compile(r"sk_live_[0-9A-Za-z]{20,}"), "Stripe live key"),
]
SECRET_FILES = re.compile(r"\.(jks|keystore|p12|pfx)$|(^|/)google-services\.json$|(^|/)\.env$", re.IGNORECASE)
TEXT_SUFFIXES = {".kt", ".kts", ".java", ".xml", ".go", ".yml", ".yaml", ".json", ".properties", ".toml", ".sh", ".py",
                 ".md", ".conf", ".sql", ".pro", ".txt", ".proto", ".gradle"}

# Lint issue ids that count as security findings when present in a SARIF report.
LINT_SECURITY_IDS = {
    "AddJavascriptInterface", "AllowAllHostnameVerifier", "AuthLeak", "BadHostnameVerifier", "ExportedContentProvider",
    "ExportedPreferenceActivity", "ExportedReceiver", "ExportedService", "GetInstance", "GrantAllUris", "HardcodedDebugMode",
    "InsecureBaseConfiguration", "PackagedPrivateKey", "SecureRandom", "SetJavaScriptEnabled", "SetWorldReadable",
    "SetWorldWritable", "TrustAllX509TrustManager", "UnprotectedSMSBroadcastReceiver", "UnsafeDynamicallyLoadedCode",
    "UnsafeProtectedBroadcastReceiver", "UseCheckPermission", "WorldReadableFiles", "WorldWriteableFiles",
    "DataExtractionRules", "AcceptsUserCertificates", "UnsafeImplicitIntentLaunch", "UnspecifiedRegisterReceiverFlag",
    "MutableImplicitPendingIntent", "InsecurePermissionProtectionLevel",
}


class Audit:
    def __init__(self, root: Path) -> None:
        self.root = root
        self.findings: list[str] = []
        self.passed: list[str] = []

    def fail(self, section: str, message: str) -> None:
        self.findings.append(f"[{section}] {message}")

    def ok(self, section: str, message: str) -> None:
        self.passed.append(f"[{section}] {message}")

    def tracked(self, *patterns: str) -> list[str]:
        out = subprocess.run(["git", "ls-files", *patterns], cwd=self.root, check=True, capture_output=True, text=True)
        return [line for line in out.stdout.splitlines() if line]


def is_test_path(path: str) -> bool:
    return any(part in path for part in ("/test/", "/androidTest/", "/testFixtures/", "/testDebug/", "testdata/", "_test.go"))


def check_logs(audit: Audit) -> None:
    result = subprocess.run(["bash", "scripts/verify_no_secrets_in_logs.sh"], cwd=audit.root, capture_output=True, text=True)
    if result.returncode != 0:
        audit.fail("logs", result.stdout.strip() or result.stderr.strip())
    else:
        audit.ok("logs", result.stdout.strip())


def resource(audit: Audit, module: str, ref: str | None) -> Path | None:
    if not ref or not ref.startswith("@xml/"):
        return None
    path = audit.root / module / "src/main/res/xml" / f"{ref.removeprefix('@xml/')}.xml"
    return path if path.exists() else None


def check_application_manifest(audit: Audit) -> None:
    manifest = audit.root / "app/src/main/AndroidManifest.xml"
    app = ET.parse(manifest).getroot().find("application")
    if app is None:
        audit.fail("manifest", "app manifest has no <application>")
        return
    expectations = {"usesCleartextTraffic": "false", "allowBackup": "false"}
    for attr, expected in expectations.items():
        actual = app.get(ANDROID + attr)
        if actual != expected:
            audit.fail("manifest", f'android:{attr} must be "{expected}" (found {actual!r})')
    for attr in ("debuggable", "testOnly"):
        if app.get(ANDROID + attr) is not None:
            audit.fail("manifest", f"android:{attr} must not be hard-coded in the manifest")
    nsc = resource(audit, "app", app.get(ANDROID + "networkSecurityConfig"))
    if nsc is None:
        audit.fail("manifest", "android:networkSecurityConfig must reference a res/xml config")
    else:
        check_network_security_config(audit, nsc)
    rules = resource(audit, "app", app.get(ANDROID + "dataExtractionRules"))
    if rules is None:
        audit.fail("manifest", "android:dataExtractionRules must reference a res/xml rule set (API 31+ device transfer)")
    else:
        check_extraction_rules(audit, rules)
    full = resource(audit, "app", app.get(ANDROID + "fullBackupContent"))
    if full is None:
        audit.fail("manifest", "android:fullBackupContent must reference a res/xml rule set (API <= 30)")
    else:
        check_full_backup_rules(audit, full)
    audit.ok("manifest", "cleartext off, backups off, network security config and extraction rules declared")


def check_network_security_config(audit: Audit, path: Path) -> None:
    root = ET.parse(path).getroot()
    for element in root.iter():
        if element.get("cleartextTrafficPermitted", "false") != "false":
            audit.fail("network", f"{path.name}: <{element.tag}> permits cleartext traffic")
    debug = root.find("debug-overrides")
    debug_nodes = set(debug.iter()) if debug is not None else set()
    for cert in root.iter("certificates"):
        if cert.get("src") == "user" and cert not in debug_nodes:
            audit.fail("network", f"{path.name}: user-installed CAs trusted outside <debug-overrides>")
    base = root.find("base-config")
    if base is None or base.get("cleartextTrafficPermitted") != "false":
        audit.fail("network", f'{path.name}: <base-config cleartextTrafficPermitted="false"> is required')
    audit.ok("network", f"{path.name}: cleartext prohibited, user CAs only in debug-overrides")


REQUIRED_DOMAINS = {"root", "file", "database", "sharedpref", "external"}


def excluded_domains(section: ET.Element | None) -> set[str]:
    if section is None:
        return set()
    return {e.get("domain", "") for e in section.findall("exclude") if e.get("path") == "."}


def check_extraction_rules(audit: Audit, path: Path) -> None:
    root = ET.parse(path).getroot()
    for name in ("cloud-backup", "device-transfer"):
        section = root.find(name)
        missing = REQUIRED_DOMAINS - excluded_domains(section)
        if missing:
            audit.fail("backup", f"{path.name}: <{name}> must exclude path='.' of domains {sorted(missing)}")
        if section is not None and section.findall("include"):
            audit.fail("backup", f"{path.name}: <{name}> must not include any data")
    audit.ok("backup", f"{path.name}: cloud backup and device transfer exclude all app data")


def check_full_backup_rules(audit: Audit, path: Path) -> None:
    root = ET.parse(path).getroot()
    missing = REQUIRED_DOMAINS - excluded_domains(root)
    if missing:
        audit.fail("backup", f"{path.name}: must exclude path='.' of domains {sorted(missing)}")
    if root.findall("include"):
        audit.fail("backup", f"{path.name}: must not include any data")


def is_launcher(component: ET.Element) -> bool:
    for intent_filter in component.findall("intent-filter"):
        actions = {a.get(ANDROID + "name") for a in intent_filter.findall("action")}
        categories = {c.get(ANDROID + "name") for c in intent_filter.findall("category")}
        if "android.intent.action.MAIN" in actions and "android.intent.category.LAUNCHER" in categories:
            return True
    return False


def check_components(audit: Audit, manifest: Path, label: str) -> int:
    app = ET.parse(manifest).getroot().find("application")
    if app is None:
        return 0
    count = 0
    for tag in COMPONENTS:
        for component in app.findall(tag):
            name = component.get(ANDROID + "name", "?")
            exported = component.get(ANDROID + "exported")
            has_filters = bool(component.findall("intent-filter"))
            if exported is None and has_filters and label != "merged":
                audit.fail("exported", f"{label}: <{tag} {name}> has intent filters but no explicit android:exported")
            if exported != "true":
                continue
            count += 1
            guarded = component.get(ANDROID + "permission") or (
                tag == "provider" and component.get(ANDROID + "readPermission") and component.get(ANDROID + "writePermission")
            )
            if guarded or name in EXPORTED_ALLOWLIST or (tag == "activity" and is_launcher(component)):
                continue
            audit.fail("exported", f"{label}: exported <{tag} {name}> is not protected by a permission")
    return count


def check_exported(audit: Audit, merged: str | None) -> None:
    total = 0
    for path in audit.tracked("*AndroidManifest.xml"):
        if path.startswith("benchmark/"):
            continue
        total += check_components(audit, audit.root / path, path)
    if merged:
        matches = sorted(glob.glob(merged, recursive=True))
        if not matches:
            audit.fail("exported", f"merged manifest {merged!r} not found (build :app:process<Variant>MainManifest first)")
        for path in matches:
            total += check_components(audit, Path(path), "merged")
    audit.ok("exported", f"{total} exported components, all permission-guarded or the launcher")


def check_flag_secure(audit: Audit) -> None:
    for path in FLAG_SECURE_REQUIRED:
        file = audit.root / path
        if not file.exists() or "FLAG_SECURE" not in file.read_text(encoding="utf-8"):
            audit.fail("flag-secure", f"{path} must apply WindowManager.LayoutParams.FLAG_SECURE")
    audit.ok("flag-secure", f"{len(FLAG_SECURE_REQUIRED)} sensitive surfaces apply FLAG_SECURE")


def strip_comment(line: str) -> str:
    stripped = line.lstrip()
    if stripped.startswith(("//", "*", "/*")):
        return ""
    return line


def check_code(audit: Audit) -> None:
    sources = [p for p in audit.tracked("*.kt", "*.java") if not is_test_path(p) and not p.startswith("benchmark/")]
    for path in sources:
        source = (audit.root / path).read_text(encoding="utf-8")
        reviewed_engine = path == ROOM_ENGINE and hashlib.sha256(source.encode("utf-8")).hexdigest() == ROOM_ENGINE_SHA256
        for number, line in enumerate(source.splitlines(), start=1):
            code = strip_comment(line)
            for pattern, reason in INSECURE_CODE:
                if reviewed_engine and reason == "WebView JavaScript enabled":
                    continue
                if pattern.search(code) and (path, reason) not in CODE_ALLOWLIST:
                    audit.fail("code", f"{path}:{number}: {reason}: {line.strip()}")
    audit.ok("code", f"{len(sources)} production sources free of insecure TLS/crypto/WebView/file patterns")


def check_secrets(audit: Audit) -> None:
    files = audit.tracked()
    for path in files:
        if SECRET_FILES.search(path):
            audit.fail("secrets", f"{path}: keystore/credential file must never be committed")
            continue
        if Path(path).suffix not in TEXT_SUFFIXES:
            continue
        try:
            text = (audit.root / path).read_text(encoding="utf-8")
        except (UnicodeDecodeError, FileNotFoundError):
            continue
        for pattern, reason in SECRET_PATTERNS:
            if pattern.search(text):
                audit.fail("secrets", f"{path}: contains a {reason}")
    audit.ok("secrets", f"{len(files)} tracked files free of keystores, private keys and cloud tokens")


def check_sarif(audit: Audit, pattern: str | None) -> None:
    if not pattern:
        return
    reports = sorted(glob.glob(pattern, recursive=True))
    hits = 0
    for report in reports:
        data = json.loads(Path(report).read_text(encoding="utf-8"))
        for run in data.get("runs", []):
            for result in run.get("results", []):
                rule = result.get("ruleId", "")
                if rule in LINT_SECURITY_IDS:
                    hits += 1
                    location = result.get("locations", [{}])[0].get("physicalLocation", {}).get("artifactLocation", {})
                    audit.fail("lint", f"{rule} in {location.get('uri', report)}")
    audit.ok("lint", f"{len(reports)} lint SARIF reports, {hits} security findings")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--merged-manifest", help="glob of a merged AndroidManifest.xml to audit as well")
    parser.add_argument("--sarif-glob", help="glob of Android lint SARIF reports to scan for security issues")
    parser.add_argument("--skip-logs", action="store_true", help="skip the log-redaction scan")
    args = parser.parse_args()

    top = subprocess.run(["git", "rev-parse", "--show-toplevel"], check=True, capture_output=True, text=True).stdout.strip()
    audit = Audit(Path(top))
    if not args.skip_logs:
        check_logs(audit)
    check_application_manifest(audit)
    check_exported(audit, args.merged_manifest)
    check_flag_secure(audit)
    check_code(audit)
    check_secrets(audit)
    check_sarif(audit, args.sarif_glob)

    failed_sections = {f.split("]")[0] + "]" for f in audit.findings}
    for line in audit.passed:
        if line.split("]")[0] + "]" not in failed_sections:
            print(f"PASS {line}")
    for line in audit.findings:
        print(f"FAIL {line}")
    print(f"security audit: {len(audit.findings)} finding(s)")
    return 1 if audit.findings else 0


if __name__ == "__main__":
    sys.exit(main())
