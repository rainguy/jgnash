#!/usr/bin/env python3
"""Regression checks for packaging task inputs and launcher line endings."""

from __future__ import annotations

import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent.parent


class PackagingBuildConfigTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.build_script = (REPO_ROOT / "jgnash-fx" / "build.gradle.kts").read_text(
            encoding="utf-8"
        )

    def test_expected_jar_manifest_declares_filename_input_provider(self) -> None:
        self.assertIn("hostRuntimeFiles.elements.map", self.build_script)
        self.assertIn(
            'inputs.property("jarNames", expectedJarNames)',
            self.build_script,
        )
        self.assertNotIn("hostRuntimeFiles.files.map { it.name }", self.build_script)

    def test_windows_launcher_tracks_every_non_target_rust_input(self) -> None:
        self.assertIn('rootProject.fileTree("rust-launcher")', self.build_script)
        self.assertIn('exclude("target/**")', self.build_script)
        rust_launcher = REPO_ROOT / "rust-launcher"
        for required in ("build.rs", "gnome-money.ico", "Cargo.toml", "Cargo.lock"):
            self.assertTrue((rust_launcher / required).is_file(), required)

    def test_unix_launcher_is_normalized_to_lf_before_staging(self) -> None:
        self.assertIn('tasks.register("normalizeUnixLauncher")', self.build_script)
        self.assertIn("from(normalizedUnixLauncher)", self.build_script)
        self.assertIn('.replace("\\r\\n", "\\n")', self.build_script)
        attributes = (REPO_ROOT / ".gitattributes").read_text(encoding="utf-8")
        self.assertIn("/jGnash text eol=lf", attributes)


if __name__ == "__main__":
    unittest.main()
