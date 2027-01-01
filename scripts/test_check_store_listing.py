#!/usr/bin/env python3
"""Self-test of check_store_listing.py: a copy of the real listing passes, and each kind of damage is found."""

import re
import shutil
import tempfile
import unittest
from pathlib import Path

from check_store_listing import ROOT, problems

FILES = ["app/build.gradle.kts", "gradle/libs.versions.toml", "store", "fastlane"]
LISTING = "fastlane/metadata/android/en-US/"


class StoreListingTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.root = Path(self.dir.name)
        for file in FILES:
            (self.root / file).parent.mkdir(parents=True, exist_ok=True)
            copy = shutil.copytree if (ROOT / file).is_dir() else shutil.copy
            copy(ROOT / file, self.root / file)
        for item in ["backend", "core", "room"]:
            (self.root / item).symlink_to(ROOT / item)

    def assert_found(self, text):
        self.assertTrue(any(text in p for p in problems(self.root)), problems(self.root))

    def test_real_listing_passes(self):
        self.assertEqual([], problems(self.root))

    def test_long_title(self):
        (self.root / LISTING / "title.txt").write_text("x" * 31)
        self.assert_found("title.txt: 31")

    def test_missing_graphic(self):
        (self.root / LISTING / "images/featureGraphic.png").unlink()
        self.assert_found("featureGraphic.png")

    def test_wrong_screenshot(self):
        images = self.root / LISTING / "images"
        shutil.copy(images / "icon.png", images / "phoneScreenshots/01_onboarding.png")
        self.assert_found("01_onboarding.png: 512x512")

    def test_new_version_needs_its_changelog_and_data_safety(self):
        gradle = self.root / "app/build.gradle.kts"
        source = gradle.read_text()
        code = int(re.search(r"versionCode = (\d+)", source)[1])
        gradle.write_text(source.replace(f"versionCode = {code}", f"versionCode = {code + 1}", 1))
        self.assert_found(f"changelogs/{code + 1}.txt")
        self.assert_found("another version")

    def test_old_target(self):
        toml = self.root / "gradle/libs.versions.toml"
        toml.write_text(toml.read_text().replace('targetSdk = "36"', 'targetSdk = "35"'))
        self.assert_found("targetSdk is 35")


if __name__ == "__main__":
    unittest.main()
