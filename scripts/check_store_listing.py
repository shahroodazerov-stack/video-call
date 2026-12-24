#!/usr/bin/env python3
"""Checks the Google Play listing against Play's limits and against the app: scripts/check_store_listing.py

Limits: https://support.google.com/googleplay/android-developer/answer/9859152 (texts) and answer/9866151 (graphics).
Target API level: https://support.google.com/googleplay/android-developer/answer/11926878.
"""

import json
import re
import struct
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REQUIRED_TARGET_SDK = 36  # New apps and updates since 31 August 2026. Google raises it every year.
TEXT_LIMITS = {"title.txt": 30, "short_description.txt": 80, "full_description.txt": 4000}
RGB, RGBA = 2, 6


def png(path: Path) -> tuple[int, int, int]:
    """Width, height and colour type of a PNG file."""
    head = path.read_bytes()[:26]
    if len(head) < 26 or head[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError(f"{path} is not a PNG file")
    width, height, _, colour = struct.unpack(">IIBB", head[16:26])
    return width, height, colour


def problems(root: Path) -> list[str]:
    found = []

    def need(ok: bool, message: str) -> None:
        if not ok:
            found.append(message)

    gradle = (root / "app/build.gradle.kts").read_text()
    code = int(re.search(r"versionCode = (\d+)", gradle)[1])
    name = re.search(r'versionName = "([^"]+)"', gradle)[1]
    target = int(re.search(r'^targetSdk = "(\d+)"', (root / "gradle/libs.versions.toml").read_text(), re.M)[1])
    need(target >= REQUIRED_TARGET_SDK, f"targetSdk is {target}, Google Play requires {REQUIRED_TARGET_SDK}")

    for locale in sorted((root / "fastlane/metadata/android").iterdir()):
        for file, limit in {**TEXT_LIMITS, f"changelogs/{code}.txt": 500}.items():
            path = locale / file
            length = len(path.read_text().strip()) if path.exists() else 0
            need(0 < length <= limit, f"{locale.name}/{file}: {length} characters, must be 1 to {limit}")

    images = root / "fastlane/metadata/android/en-US/images"
    for file, expected in {"icon.png": (512, 512, RGBA), "featureGraphic.png": (1024, 500, RGB)}.items():
        path = images / file
        need(path.exists() and png(path) == expected, f"{file}: must be a PNG with width, height, colour type {expected}")
    icon = images / "icon.png"
    need(not icon.exists() or icon.stat().st_size <= 1024 * 1024, "icon.png: larger than 1 MB")
    shots = sorted((images / "phoneScreenshots").glob("*.png"))
    need(2 <= len(shots) <= 8, f"{len(shots)} phone screenshots, must be 2 to 8")
    for shot in shots:
        width, height, colour = png(shot)
        short, long = sorted((width, height))
        need(
            320 <= short and long <= 3840 and long <= 2.3 * short and colour == RGB and shot.stat().st_size <= 8 * 1024 * 1024,
            f"{shot.name}: {width}x{height}, colour type {colour}, does not meet Play's rules",
        )

    safety = json.loads((root / "store/data_safety.json").read_text())
    need(
        (safety["app"]["version_code"], safety["app"]["version_name"]) == (code, name),
        f"store/data_safety.json is for another version than {name} ({code})",
    )
    for item in safety["collected"]:
        for evidence in item["evidence"]:
            need((root / evidence).exists(), f"store/data_safety.json: {evidence} does not exist")
    return found


if __name__ == "__main__":
    failures = problems(ROOT)
    for failure in failures:
        print(f"FAIL {failure}")
    print("RESULT: FAIL" if failures else "RESULT: PASS")
    sys.exit(bool(failures))
