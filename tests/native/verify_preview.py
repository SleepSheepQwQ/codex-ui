"""Verify the installed app/test pair before publishing the preview artifact."""

import base64
import hashlib
import re
import subprocess
import sys
from xml.etree import ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
PREVIEW = "dev.codexui.preview.instant"
PROFILES = {
    "instant": (PREVIEW, "Codex UI Instant"),
    "agentfix": ("dev.codexui.preview.agentfix", "Codex UI Agent Fix"),
}
BEGIN = "-----BEGIN CERTIFICATE-----"
END = "-----END CERTIFICATE-----"


def manifest(analyzer, path, expected):
    # aapt dump badging also tries to resolve the platform launcher icon.
    data = subprocess.check_output([analyzer, "manifest", "print", path])
    root = ET.fromstring(data)
    if root.get("package") != expected:
        raise SystemExit(f"Expected {expected} in {path}, got {root.get('package')}")
    return root


def signer(apksigner, path):
    # Verify first. Signer labels vary by build-tools version and SDK range;
    # one certificate can appear more than once in the verified report.
    report = subprocess.check_output(
        [apksigner, "verify", "--print-certs-pem", path], text=True
    )
    blocks = re.findall(f"{BEGIN}(.*?){END}", report, re.S)
    if len(blocks) != report.count(BEGIN) or len(blocks) != report.count(END):
        raise SystemExit(f"Incomplete signing certificate in {path}")
    try:
        certs = {base64.b64decode("".join(block.split()), validate=True) for block in blocks}
    except ValueError as error:
        raise SystemExit(f"Malformed signing certificate in {path}: {error}") from error
    if len(certs) != 1 or b"" in certs:
        raise SystemExit(f"Expected one nonempty signing certificate in {path}, found {len(certs)}")
    cert = certs.pop()
    print(f"{path} signer SHA-256: {hashlib.sha256(cert).hexdigest()}")
    return cert


def verify(analyzer, apksigner, app, tests, profile="instant"):
    if profile not in PROFILES:
        raise SystemExit("Unknown preview profile")
    package, label = PROFILES[profile]
    application = manifest(analyzer, app, package).find("application")
    if application is None or application.get(ANDROID + "label") != label:
        raise SystemExit("Wrong preview application label")
    activity = application.find(f"activity[@{ANDROID}name='dev.codexui.MainActivity']")
    if activity is None or activity.get(ANDROID + "exported") != "true" or not any(
        intent.find(f"action[@{ANDROID}name='android.intent.action.MAIN']") is not None
        and intent.find(f"category[@{ANDROID}name='android.intent.category.LAUNCHER']") is not None
        for intent in activity.findall("intent-filter")
    ):
        raise SystemExit("Preview MainActivity is not a launcher")
    targets = manifest(analyzer, tests, package + ".test").findall("instrumentation")
    if len(targets) != 1 or targets[0].get(ANDROID + "targetPackage") != package:
        raise SystemExit("Instrumentation does not target the preview")
    print("Verified preview package, label, launcher and instrumentation target")
    if signer(apksigner, app) != signer(apksigner, tests):
        raise SystemExit("Preview APKs have different signing certificates")


if __name__ == "__main__":
    verify(*sys.argv[1:])
