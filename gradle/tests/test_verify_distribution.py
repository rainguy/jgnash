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

from unicode_archive_cases import UNICODE_COLLISIONS
from win32_archive_cases import WIN32_UNEXTRACTABLE_PATHS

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
    # ZipInfo sanitizes os.sep to "/" on Windows; keep the exact raw entry name
    # so backend separator cases are exercised on every host.
    info.filename = name
    info.orig_filename = name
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
    (root / "jGnash").write_bytes(b"#!/usr/bin/env sh\nexec \"$0\"\n")
    (bin_dir / "jgnash").write_bytes(
        ("#!/usr/bin/env sh\n" + start_script_text(classpath_jars or jars, windows=False)).encode(
            "utf-8"
        )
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


def default_jars(classifier: str) -> set[str]:
    return {
        f"jgnash-fx-{VERSION}.jar",
        "jgnash-core-1.0.jar",
        *(f"javafx-{module}-{JAVAFX_VERSION}-{classifier}.jar" for module in MODULES),
    }


def namespace(target: str = "linux-x64", expected_jars: set[str] | None = None) -> argparse.Namespace:
    classifier = {"linux-x64": "linux", "windows-x64": "win", "macos-aarch64": "mac-aarch64"}[target]
    return argparse.Namespace(
        archive=Path("ignored.zip"),
        target=target,
        version=VERSION,
        javafx_version=JAVAFX_VERSION,
        fx_classifier=classifier,
        java_home=Path("/unused"),
        report=Path("ignored-report.json"),
        _expected_lib_jars=sorted(default_jars(classifier) if expected_jars is None else expected_jars),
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
            (root / "bin" / "jgnash").write_bytes(
                ("#!/usr/bin/env sh\n" + start_script_text(wrong, windows=False)).encode("utf-8")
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

    def test_rejects_crlf_and_shebang_less_unix_entry_points(self) -> None:
        for script, data in (
            ("jGnash", b"#!/usr/bin/env sh\r\nexec \"$0\"\r\n"),
            ("bin/jgnash", b"#!/bin/sh\r\nCLASSPATH=$APP_HOME/lib/jgnash-core-1.0.jar\r\n"),
            ("jGnash", b"echo no shebang\n"),
        ):
            with self.subTest(script=script, data=data), tempfile.TemporaryDirectory() as directory:
                root = Path(directory) / ROOT
                build_tree(root)
                (root / script).write_bytes(data)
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
            (root / "bin" / "jgnash").write_bytes(
                b"#!/usr/bin/env sh\nCLASSPATH=$APP_HOME/lib/*\n"
            )
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_layout(root, namespace())


class ExactLayoutTests(unittest.TestCase):
    def test_rejects_extra_misplaced_and_case_variant_jars(self) -> None:
        cases = (
            ("extra jar in lib", lambda root: (root / "lib" / "extra.jar").write_bytes(b"x")),
            ("case variant jar in lib", lambda root: (root / "lib" / "extra.JAR").write_bytes(b"x")),
            ("extra jar in plugins", lambda root: (root / "plugins" / "extra.jar").write_bytes(b"x")),
            ("nested jar path", lambda root: (root / "lib" / "nested").mkdir() or
             (root / "lib" / "nested" / "jgnash-core-1.0.jar").write_bytes(b"x")),
            ("non-jar in lib", lambda root: (root / "lib" / "notes.txt").write_text("x", encoding="utf-8")),
            ("unexpected plugin jar", lambda root: (root / "plugins" / "other-1.0.jar").write_bytes(b"x")),
        )
        for label, mutate in cases:
            with self.subTest(case=label), tempfile.TemporaryDirectory() as directory:
                root = Path(directory) / ROOT
                build_tree(root)
                mutate(root)
                with self.assertRaises(verifier.VerificationError):
                    verifier.verify_layout(root, namespace())

    def test_rejects_wrong_expected_javafx_version_or_missing_fx(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / ROOT
            build_tree(root)
            expected = default_jars("linux")
            expected.remove(f"javafx-web-{JAVAFX_VERSION}-linux.jar")
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_layout(root, namespace(expected_jars=expected))

    def test_reads_expected_jar_list_from_file(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            workspace = Path(directory)
            root = workspace / ROOT
            jars = build_tree(root)
            expected_file = workspace / "expected.txt"
            expected_file.write_bytes(("\n".join(sorted(jars)) + "\n").encode("utf-8"))
            args = namespace()
            del args._expected_lib_jars
            args.expected_jars_file = expected_file
            layout = verifier.verify_layout(root, args)
            self.assertEqual(layout["libJars"], len(jars))

            expected_file.write_bytes(b"lib/evil.jar\n")
            invalid = namespace()
            del invalid._expected_lib_jars
            invalid.expected_jars_file = expected_file
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_layout(root, invalid)

    def test_windows_launcher_hash_matches_fresh_source(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            workspace = Path(directory)
            root = workspace / f"jGnash-{VERSION}-windows-x64"
            build_tree(root, classifier="win")
            (root / "jGnash").unlink()
            (root / "jGnash.exe").write_bytes(b"fresh-launcher")
            source = workspace / "jGnash.exe"
            source.write_bytes(b"fresh-launcher")
            args = namespace("windows-x64")
            args.launcher_source = source
            self.assertEqual(
                verifier.verify_windows_launcher_identity(root, args),
                verifier.sha256(source),
            )
            source.write_bytes(b"stale-launcher")
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_windows_launcher_identity(root, args)
            del args.launcher_source
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_windows_launcher_identity(root, args)


class FirstRunProbeTests(unittest.TestCase):
    def test_parses_marker_and_rejects_missing_marker(self) -> None:
        output = "logs\nFIRST_RUN_SMOKE: PASS stageShowing=true plugins=x\n"
        self.assertEqual(
            verifier.parse_first_run_smoke(output),
            "PASS stageShowing=true plugins=x",
        )
        with self.assertRaises(ValueError):
            verifier.parse_first_run_smoke("no marker here")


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
            [f"{ROOT}/README.adoc", f"{ROOT}/readme.adoc"],
            ["/absolute.txt"],
            [f"{ROOT}\\README.adoc"],
            ["C:/evil.txt"],
            [f"{ROOT}/./evil.txt"],
            [f"{ROOT}//evil.txt"],
            [f"{ROOT}/README.adoc."],
            [f"{ROOT}/README.adoc "],
            [f"{ROOT}/CON"],
            [f"{ROOT}/con.txt"],
            [f"{ROOT}/COM1.log"],
            [f"{ROOT}/LPT9"],
            [f"{ROOT}/NUL/data"],
            [f"{ROOT}/lib/evil.jar", f"{ROOT}/lib/evil.jar/nested.jar"],
            [f"{ROOT}/lib/evil.jar/nested.jar", f"{ROOT}/lib/evil.jar"],
        )
        for entries in cases:
            with self.subTest(entries=entries), tempfile.TemporaryDirectory() as directory:
                archive = Path(directory) / "distribution.zip"
                with zipfile.ZipFile(archive, "w") as bundle:
                    for entry in entries:
                        add_entry(bundle, entry, b"data")
                with self.assertRaises(verifier.VerificationError):
                    verifier.extract_archive(archive, Path(directory) / "out")
                self.assertFalse((Path(directory) / "out").exists())


    def test_rejects_win32_unextractable_entries_before_any_writes(self) -> None:
        for entry, message in WIN32_UNEXTRACTABLE_PATHS:
            with self.subTest(entry=entry), tempfile.TemporaryDirectory() as directory:
                archive = Path(directory) / "distribution.zip"
                with zipfile.ZipFile(archive, "w") as bundle:
                    add_entry(bundle, f"{ROOT}/README.adoc", b"valid entry first")
                    add_entry(bundle, f"{ROOT}/{entry}", b"data")
                destination = Path(directory) / "out"
                with self.assertRaisesRegex(verifier.VerificationError, message):
                    verifier.extract_archive(archive, destination)
                self.assertFalse(destination.exists())

    def test_rejects_unicode_normalization_collisions_before_any_writes(self) -> None:
        for first, second, message in UNICODE_COLLISIONS:
            with self.subTest(first=first, second=second), tempfile.TemporaryDirectory() as directory:
                archive = Path(directory) / "distribution.zip"
                with zipfile.ZipFile(archive, "w") as bundle:
                    add_entry(bundle, f"{ROOT}/README.adoc", b"valid entry first")
                    add_entry(bundle, f"{ROOT}/{first}", b"one")
                    add_entry(bundle, f"{ROOT}/{second}", b"two")
                destination = Path(directory) / "out"
                with self.assertRaisesRegex(verifier.VerificationError, message):
                    verifier.extract_archive(archive, destination)
                self.assertFalse(destination.exists())

    def test_archive_helper_preserves_raw_entry_names(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "distribution.zip"
            raw = f"{ROOT}\\README.adoc"
            with zipfile.ZipFile(archive, "w") as bundle:
                add_entry(bundle, raw, b"data")
            with zipfile.ZipFile(archive) as bundle:
                infos = bundle.infolist()
            self.assertEqual([info.orig_filename for info in infos], [raw])
            self.assertEqual(verifier.raw_entry_name(infos[0]), raw)
            self.assertFalse(verifier.raw_entry_is_dir(infos[0]))


class EnvironmentTests(unittest.TestCase):
    def test_isolated_environment_isolates_home_cache_and_java_home(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            for name in ("home", "home with spaces"):
                with self.subTest(name=name):
                    home = (Path(directory) / name).resolve()
                    java_home = (Path(directory) / "jdk").resolve()
                    environment = verifier.isolated_environment(home, java_home)
                    options = environment["JAVA_TOOL_OPTIONS"]
                    expected = f'"{home}"' if any(c.isspace() for c in str(home)) else str(home)

                    self.assertEqual(environment["HOME"], str(home))
                    self.assertIn("-Djava.security.manager=allow", options)
                    self.assertIn(f"-Duser.home={expected} ", options)
                    self.assertIn(
                        "-Djava.util.prefs.PreferencesFactory=jgnash.util.prefs.MapPreferencesFactory",
                        options,
                    )
                    self.assertEqual(environment["JAVA_HOME"], str(java_home))
                    self.assertTrue(environment["PATH"].startswith(str(java_home / "bin")))

    def test_jvm_property_quotes_only_when_needed(self) -> None:
        self.assertEqual(verifier.jvm_property("user.home", Path("home")), "-Duser.home=home")
        self.assertEqual(
            verifier.jvm_property("user.home", Path("home with spaces")),
            '-Duser.home="home with spaces"',
        )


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
                    "--expected-jars-file", str(workspace / "expected.txt"),
                    "--monocle-jar", str(workspace / "monocle.jar"),
                    "--report", str(report),
                ],
            ), mock.patch.object(verifier, "verify_layout", return_value={
                "libJars": 2, "javafxJars": [], "pluginActivator": "example.Plugin",
            }), mock.patch.object(verifier, "verify_offline_probe", return_value="probe ok"), \
               mock.patch.object(verifier, "verify_first_run", return_value="first run ok"), \
               mock.patch.object(verifier, "verify_launchers", return_value="launcher ok"):
                verifier.main()

            data = json.loads(report.read_text(encoding="utf-8"))
            self.assertEqual(data["target"], "linux-x64")
            self.assertEqual(data["archiveSha256"], verifier.sha256(archive))
            self.assertEqual(data["checks"]["offlineProbe"], "probe ok")
            self.assertEqual(data["checks"]["firstRunSmoke"], "first run ok")
            self.assertIsNone(data["launcherSha256"])


if __name__ == "__main__":
    unittest.main()
