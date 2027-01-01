#!/usr/bin/env python3
"""Unit tests for gradle/verify-distribution.py."""

from __future__ import annotations

import argparse
import importlib.util
import json
import os
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

VERIFIER_PATH = Path(__file__).resolve().parent.parent / "verify-distribution.py"
SPEC = importlib.util.spec_from_file_location("verify_distribution", VERIFIER_PATH)
assert SPEC is not None and SPEC.loader is not None
verifier = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = verifier
SPEC.loader.exec_module(verifier)

VERSION = "3.7.8"
JAVAFX_VERSION = "21.0.12"
ROOT = f"jGnash-{VERSION}-linux-x64"
MODULES = ("base", "controls", "fxml", "graphics", "media", "swing", "web")


def write_jar(path: Path, entries: dict[str, bytes]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w") as archive:
        for name, data in entries.items():
            archive.writestr(name, data)


def add_entry(archive: zipfile.ZipFile, name: str, data: bytes, mode: int = 0o644) -> None:
    info = zipfile.ZipInfo(name)
    info.external_attr = (0o100000 | mode) << 16
    archive.writestr(info, data)


def start_script_text(jars: list[str], *, windows: bool) -> str:
    if windows:
        entries = ";".join(f"$APP_HOME\\lib\\{jar}" for jar in jars)
        return f"set CLASSPATH={entries}\r\n"
    entries = ":".join(f"$APP_HOME/lib/{jar}" for jar in jars)
    return f"CLASSPATH={entries}\n"


def build_tree(
    root: Path,
    *,
    version: str = VERSION,
    javafx_version: str = JAVAFX_VERSION,
    classifier: str = "linux",
    extra_jars: tuple[str, ...] = (),
    missing_jars: tuple[str, ...] = (),
    include_app_bootloader: bool = False,
    classpath_jars: list[str] | None = None,
    executable: bool = True,
) -> set[str]:
    lib = root / "lib"
    lib.mkdir(parents=True, exist_ok=True)
    jars = [f"jgnash-fx-{version}.jar", "jgnash-core-1.0.jar"]
    for module in MODULES:
        jars.append(f"javafx-{module}-{javafx_version}-{classifier}.jar")
    jars.extend(extra_jars)
    jars = [jar for jar in jars if jar not in set(missing_jars)]
    for jar in jars:
        if jar == f"jgnash-fx-{version}.jar":
            entries = {"jgnash/app/jGnash.class": b""}
            if include_app_bootloader:
                entries["jgnash/bootloader/BootLoader.class"] = b""
            write_jar(lib / jar, entries)
        else:
            write_jar(lib / jar, {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\n"})

    plugin_manifest = (
        "Manifest-Version: 1.0\n"
        "Plugin-Activator: net.bzzt.swift.mt940.Mt940Plugin\n"
        "Plugin-Version: 2.25\n"
    )
    write_jar(
        root / "plugins" / f"mt940-{version}.jar",
        {"META-INF/MANIFEST.MF": plugin_manifest.encode("utf-8")},
    )
    for document in verifier.REQUIRED_DOCUMENTS:
        (root / document).write_text("document", encoding="utf-8")
    bin_dir = root / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    (root / "jGnash").write_text("#!/usr/bin/env sh\nexec \"$0\"\n", encoding="utf-8")
    (bin_dir / "jgnash").write_text(
        "#!/usr/bin/env sh\n" + start_script_text(classpath_jars or jars, windows=False),
        encoding="utf-8",
    )
    (bin_dir / "jgnash.bat").write_text(
        start_script_text(classpath_jars or jars, windows=True),
        encoding="utf-8",
    )
    if executable:
        (root / "jGnash").chmod(0o755)
        (bin_dir / "jgnash").chmod(0o755)
        (bin_dir / "jgnash.bat").chmod(0o755)
    return set(jars)


def namespace(target: str = "linux-x64") -> argparse.Namespace:
    classifier = {"linux-x64": "linux", "windows-x64": "win", "macos-aarch64": "mac-aarch64"}[target]
    return argparse.Namespace(
        archive=Path("ignored.zip"),
        target=target,
        version=VERSION,
        javafx_version=JAVAFX_VERSION,
        fx_classifier=classifier,
        java_home=Path("/unused"),
        report=Path("ignored-report.json"),
    )


class LayoutTests(unittest.TestCase):
    def test_accepts_complete_linux_distribution(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ROOT
            jars = build_tree(root)

            layout = verifier.verify_layout(root, namespace())

            self.assertEqual(layout["libJars"], len(jars))
            self.assertEqual(
                layout["pluginActivator"],
                "net.bzzt.swift.mt940.Mt940Plugin",
            )

    def test_rejects_foreign_or_missing_javafx_jars(self) -> None:
        cases = [
            {"extra_jars": (f"javafx-base-{JAVAFX_VERSION}-win.jar",)},
            {"missing_jars": (f"javafx-web-{JAVAFX_VERSION}-linux.jar",)},
        ]
        for options in cases:
            with self.subTest(options=options), tempfile.TemporaryDirectory() as directory:
                root = Path(directory) / ROOT
                build_tree(root, **options)
                with self.assertRaises(verifier.VerificationError):
                    verifier.verify_layout(root, namespace())

    def test_rejects_bootloader_content_and_missing_documents(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ROOT
            build_tree(root, include_app_bootloader=True)
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_layout(root, namespace())

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ROOT
            build_tree(root)
            (root / "Manual.pdf").unlink()
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_layout(root, namespace())

    def test_rejects_start_script_classpath_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ROOT
            jars = build_tree(root)
            wrong = sorted(jars - {f"jgnash-fx-{VERSION}.jar"})
            (root / "bin" / "jgnash").write_text(
                "#!/usr/bin/env sh\n" + start_script_text(wrong, windows=False),
                encoding="utf-8",
            )
            with self.assertRaises(verifier.VerificationError) as raised:
                verifier.verify_layout(root, namespace())
            self.assertIn("classpath mismatch", str(raised.exception))

    def test_rejects_non_executable_unix_launchers_and_wrong_launcher(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ROOT
            build_tree(root, executable=False)
            if os.name == "nt":
                # Windows os.access always reports existing files as executable;
                # simulate the POSIX permission result for this layout check.
                with mock.patch.object(verifier.os, "access", return_value=False):
                    with self.assertRaises(verifier.VerificationError):
                        verifier.verify_layout(root, namespace())
            else:
                with self.assertRaises(verifier.VerificationError):
                    verifier.verify_layout(root, namespace())
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ROOT
            build_tree(root)
            (root / "jGnash.exe").write_bytes(b"")
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_layout(root, namespace())

    def test_accepts_windows_distribution_layout(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / f"jGnash-{VERSION}-windows-x64"
            build_tree(root, classifier="win")
            (root / "jGnash").unlink()
            (root / "jGnash.exe").write_bytes(b"launcher")

            layout = verifier.verify_layout(root, namespace("windows-x64"))

            self.assertEqual(layout["pluginActivator"], "net.bzzt.swift.mt940.Mt940Plugin")

    def test_accepts_windows_wildcard_start_script_and_rejects_unix_wildcard(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / f"jGnash-{VERSION}-windows-x64"
            jars = build_tree(root, classifier="win")
            (root / "jGnash").unlink()
            (root / "jGnash.exe").write_bytes(b"launcher")
            (root / "bin" / "jgnash.bat").write_bytes(
                b"set CLASSPATH=%APP_HOME%\\lib\\*\r\n"
            )

            verifier.verify_layout(root, namespace("windows-x64"))

            self.assertIn(f"javafx-base-{JAVAFX_VERSION}-win.jar", jars)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ROOT
            build_tree(root)
            (root / "bin" / "jgnash").write_text(
                "#!/usr/bin/env sh\nCLASSPATH=$APP_HOME/lib/*\n",
                encoding="utf-8",
            )
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_layout(root, namespace())


class ArchiveTests(unittest.TestCase):
    def test_extracts_entries_and_preserves_execute_bits(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "distribution.zip"
            with zipfile.ZipFile(archive, "w") as bundle:
                add_entry(bundle, f"{ROOT}/bin/jgnash", b"#!/bin/sh\n", 0o755)
                add_entry(bundle, f"{ROOT}/README.adoc", b"readme")
            destination = Path(directory) / "out"

            verifier.extract_archive(archive, destination)

            extracted = destination / ROOT / "bin" / "jgnash"
            self.assertTrue(extracted.is_file())
            self.assertTrue(os.access(extracted, os.X_OK))

    def test_rejects_unsafe_and_duplicate_entries(self) -> None:
        cases = (
            [f"{ROOT}/../evil.txt"],
            [f"{ROOT}/README.adoc", f"{ROOT}/README.adoc"],
            ["/absolute.txt"],
        )
        for entries in cases:
            with self.subTest(entries=entries), tempfile.TemporaryDirectory() as directory:
                archive = Path(directory) / "distribution.zip"
                with zipfile.ZipFile(archive, "w") as bundle:
                    for entry in entries:
                        add_entry(bundle, entry, b"data")
                with self.assertRaises(verifier.VerificationError):
                    verifier.extract_archive(archive, Path(directory) / "out")


class EnvironmentTests(unittest.TestCase):
    def test_isolated_environment_isolates_home_cache_and_java_home(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory) / "home"
            java_home = Path(directory) / "jdk"

            environment = verifier.isolated_environment(home, java_home)

            self.assertEqual(environment["HOME"], str(home.resolve()))
            self.assertIn("-Djava.security.manager=allow", environment["JAVA_TOOL_OPTIONS"])
            self.assertIn(f"-Duser.home={home.resolve()}", environment["JAVA_TOOL_OPTIONS"])
            self.assertEqual(environment["JAVA_HOME"], str(java_home.resolve()))
            self.assertTrue(environment["PATH"].startswith(str(java_home.resolve() / "bin")))


class MainTests(unittest.TestCase):
    def test_reports_verified_archive(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            workspace = Path(directory)
            archive = workspace / f"jgnash-{VERSION}-linux-x64-bin.zip"
            with zipfile.ZipFile(archive, "w") as bundle:
                add_entry(bundle, f"{ROOT}/README.adoc", b"content")
            report = workspace / "report" / "linux-x64.json"
            with mock.patch.object(
                sys,
                "argv",
                [
                    "verify-distribution.py",
                    "--archive", str(archive),
                    "--target", "linux-x64",
                    "--version", VERSION,
                    "--javafx-version", JAVAFX_VERSION,
                    "--fx-classifier", "linux",
                    "--java-home", str(workspace / "jdk"),
                    "--report", str(report),
                ],
            ), mock.patch.object(verifier, "verify_layout", return_value={
                "libJars": 2, "javafxJars": [], "pluginActivator": "example.Plugin",
            }), mock.patch.object(verifier, "verify_offline_probe", return_value="probe ok"), \
               mock.patch.object(verifier, "verify_launchers", return_value="launcher ok"):
                verifier.main()

            data = json.loads(report.read_text(encoding="utf-8"))
            self.assertEqual(data["target"], "linux-x64")
            self.assertEqual(data["archiveSha256"], verifier.sha256(archive))
            self.assertEqual(data["checks"]["offlineProbe"], "probe ok")


if __name__ == "__main__":
    unittest.main()
