#!/usr/bin/env python3
"""Checks for launcher line ending source policy."""

from __future__ import annotations

import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent.parent


class PackagingBuildConfigTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.build_script = (REPO_ROOT / "build-logic/src/main/kotlin/jgnash/buildlogic/PlatformDistributions.kt").read_text(
            encoding="utf-8"
        )

    def test_unix_launcher_is_normalized_to_lf_before_staging(self) -> None:
        self.assertIn('tasks.register("normalizeUnixLauncher")', self.build_script)
        self.assertIn("from(normalizedUnixLauncher)", self.build_script)
        self.assertIn('.replace("\\r\\n", "\\n")', self.build_script)
        attributes = (REPO_ROOT / ".gitattributes").read_text(encoding="utf-8")
        self.assertIn("/jGnash text eol=lf", attributes)


if __name__ == "__main__":
    unittest.main()
