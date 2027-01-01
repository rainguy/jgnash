"""Tests for the shared first-run preference isolation controls."""

import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import first_run_probe as probe


class PreferenceSentinelTests(unittest.TestCase):
    def test_requires_the_default_backend_to_read_the_seeded_sentinel(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            workspace = Path(directory)
            home = (workspace / "isolated home").resolve()
            # Simulate an old/unreadable file: seeding appears to succeed, but
            # the independent JVM refuses to treat it as a positive control.
            java_options = {name: "non-default factory" for name in (
                "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS",
            )}
            results = [
                SimpleNamespace(returncode=0, stdout="", stderr=""),
                SimpleNamespace(returncode=1, stdout="", stderr="could not read"),
            ]
            with mock.patch.object(probe, "sys", SimpleNamespace(platform="linux")), \
                    mock.patch.dict(probe.os.environ, java_options), \
                    mock.patch.object(probe.subprocess, "run", side_effect=results) as run:
                with self.assertRaisesRegex(probe.PreferenceSentinelError, "could not read"):
                    probe.seed_preference_sentinel(Path("jdk"), workspace, home)

            self.assertEqual([call.args[0][-3] for call in run.call_args_list], ["seed", "read"])
            for call in run.call_args_list:
                self.assertIn(f"-Duser.home={home}", call.args[0])
                self.assertTrue(java_options.keys().isdisjoint(call.kwargs["env"]))

    def test_windows_and_macos_do_not_start_the_default_preferences_backend(self) -> None:
        unused = Path("unused")
        for platform in ("win32", "darwin"):
            with self.subTest(platform=platform), \
                    mock.patch.object(probe, "sys", SimpleNamespace(platform=platform)), \
                    mock.patch.object(probe.subprocess, "run") as run:
                self.assertIsNone(probe.seed_preference_sentinel(unused, unused, unused))
                run.assert_not_called()

    def test_rejects_modified_or_removed_sentinel(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "prefs.xml"
            path.write_bytes(b"verified sentinel")
            sentinel = (path, path.read_bytes())
            self.assertIn("unchanged", probe.verify_preference_sentinel(sentinel))
            path.write_bytes(b"changed")
            with self.assertRaisesRegex(probe.PreferenceSentinelError, "modified"):
                probe.verify_preference_sentinel(sentinel)
            path.unlink()
            with self.assertRaisesRegex(probe.PreferenceSentinelError, "modified"):
                probe.verify_preference_sentinel(sentinel)
