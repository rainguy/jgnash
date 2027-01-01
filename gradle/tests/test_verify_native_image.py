#!/usr/bin/env python3
"""Unit tests for gradle/verify-native-image.py."""

from __future__ import annotations

import importlib.util
import os
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

VERIFIER_PATH = Path(__file__).resolve().parent.parent / "verify-native-image.py"
SPEC = importlib.util.spec_from_file_location("verify_native_image", VERIFIER_PATH)
assert SPEC is not None and SPEC.loader is not None
verifier = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = verifier
SPEC.loader.exec_module(verifier)


def launcher_config(separator: str, entries: list[str], *, crlf: bool = False) -> str:
    newline = "\r\n" if crlf else "\n"
    lines = ["[Application]"]
    for index, entry in enumerate(entries):
        lines.append(f"app.classpath=$APPDIR{separator}{entry}")
        if index == 0:
            lines.append("app.mainclass=jgnash.app.jGnash")
    lines.extend([
        "",
        "[JavaOptions]",
        "java-options=-Djpackage.app-version=3.7.6",
    ])
    return newline.join(lines) + newline


class LauncherConfigTests(unittest.TestCase):
    def test_parses_windows_and_posix_classpaths_and_normalizes_entries(self) -> None:
        for separator, crlf in (("/", False), ("\\", True)):
            with self.subTest(separator=separator):
                with tempfile.TemporaryDirectory() as directory:
                    app_directory = Path(directory) / "app"
                    app_directory.mkdir()
                    names = [
                        "jgnash-fx-3.7.6.jar",
                        "javafx-base-21.0.12-win.jar",
                        "other.jar",
                    ]
                    for name in names:
                        (app_directory / name).write_bytes(b"")
                    text = launcher_config(separator, names, crlf=crlf)

                    config = verifier.parse_launcher_config(text)
                    paths = verifier.validate_launcher_config(config, app_directory, "3.7.6")

                    self.assertEqual([path.name for path in paths], names)

    def test_rejects_a_classpath_missing_application_or_javafx_jars(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            app_directory = Path(directory) / "app"
            app_directory.mkdir()
            for name in (
                "jgnash-fx-3.7.6.jar",
                "javafx-base-21.0.12-linux.jar",
                "other.jar",
            ):
                (app_directory / name).write_bytes(b"")
            config = verifier.parse_launcher_config(
                launcher_config("/", ["jgnash-fx-3.7.6.jar", "other.jar"])
            )

            with self.assertRaises(verifier.VerificationError) as raised:
                verifier.validate_launcher_config(config, app_directory, "3.7.6")

            self.assertIn("javafx-base-21.0.12-linux.jar", str(raised.exception))

    def test_rejects_unsafe_or_non_appdir_classpath_entries(self) -> None:
        bad_entries = [
            r"$APPDIR\..\evil.jar",
            "$APPDIR//evil.jar",
            "/absolute.jar",
            "C:\\absolute.jar",
        ]
        for entry in bad_entries:
            with self.subTest(entry=entry):
                with tempfile.TemporaryDirectory() as directory:
                    app_directory = Path(directory) / "app"
                    app_directory.mkdir()
                    (app_directory / "jgnash-fx-3.7.6.jar").write_bytes(b"")
                    text = launcher_config("/", ["jgnash-fx-3.7.6.jar"]).replace(
                        "app.classpath=$APPDIR/jgnash-fx-3.7.6.jar",
                        f"app.classpath={entry}",
                    )
                    config = verifier.parse_launcher_config(text)

                    with self.assertRaises(verifier.VerificationError):
                        verifier.validate_launcher_config(config, app_directory, "3.7.6")

    def test_requires_expected_main_class_and_rejects_default_arguments(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            app_directory = Path(directory) / "app"
            app_directory.mkdir()
            (app_directory / "jgnash-fx-3.7.6.jar").write_bytes(b"")
            text = launcher_config("/", ["jgnash-fx-3.7.6.jar"])

            wrong_class = verifier.parse_launcher_config(
                text.replace("jgnash.app.jGnash", "example.Main")
            )
            with self.assertRaises(verifier.VerificationError):
                verifier.validate_launcher_config(wrong_class, app_directory, "3.7.6")

            for arguments in ("--bypassBootloader", "--other"):
                with self.subTest(arguments=arguments):
                    with_arguments = verifier.parse_launcher_config(
                        text + f"\n[ArgOptions]\narguments={arguments}\n"
                    )
                    with self.assertRaises(verifier.VerificationError):
                        verifier.validate_launcher_config(with_arguments, app_directory, "3.7.6")

    def test_copied_launcher_config_preserves_native_separator_and_newlines(self) -> None:
        for separator, crlf in (("/", False), ("\\", True)):
            with self.subTest(separator=separator):
                text = launcher_config(separator, ["jgnash-fx-3.7.6.jar"], crlf=crlf)
                config = verifier.parse_launcher_config(text)

                copied = verifier.rewrite_cfg_for_probe(
                    text, text.encode("utf-8"), config
                ).decode("utf-8")

                self.assertIn("app.mainclass=NativeImageProbe", copied)
                self.assertIn(
                    f"app.classpath=$APPDIR{separator}native-image-probe.jar",
                    copied,
                )
                if crlf:
                    self.assertIn("\r\n", copied)

    def test_copied_launcher_config_can_target_first_run_probe(self) -> None:
        text = launcher_config("/", ["jgnash-fx-3.7.6.jar"])
        config = verifier.parse_launcher_config(text)

        copied = verifier.rewrite_cfg_for_probe(
            text,
            text.encode("utf-8"),
            config,
            main_class="FirstRunProbe",
            classpath_entries=("first-run-probe.jar", "openjfx-monocle-21.0.2.jar"),
        ).decode("utf-8")

        self.assertIn("app.mainclass=FirstRunProbe", copied)
        self.assertIn("app.classpath=$APPDIR/first-run-probe.jar", copied)
        self.assertIn("app.classpath=$APPDIR/openjfx-monocle-21.0.2.jar", copied)
        self.assertNotIn("NativeImageProbe", copied)


class BootloaderRemovalTests(unittest.TestCase):
    def test_rejects_bootloader_classes_and_resources_in_application_jars(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            clean = Path(directory) / "clean.jar"
            with zipfile.ZipFile(clean, "w") as archive:
                archive.writestr("jgnash/app/jGnash.class", b"")
            verifier.verify_no_bootloader_content({"clean.jar": clean})

            for entry in (
                "jgnash/bootloader/BootLoader.class",
                "jgnash/bootloader/bootloader.properties",
            ):
                with self.subTest(entry=entry):
                    dirty = Path(directory) / "dirty.jar"
                    with zipfile.ZipFile(dirty, "w") as archive:
                        archive.writestr(entry, b"")
                    with self.assertRaises(verifier.VerificationError):
                        verifier.verify_no_bootloader_content({"dirty.jar": dirty})


class RuntimeReleaseTests(unittest.TestCase):
    def test_reads_release_from_explicit_runtime_home(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            runtime_home = Path(directory) / "Contents/runtime/Contents/Home"
            runtime_home.mkdir(parents=True)
            (runtime_home / "release").write_text(
                'JAVA_VERSION="21.0.13.1"\n'
                f'MODULES="{" ".join(sorted(verifier.REQUIRED_MODULES))}"\n',
                encoding="utf-8",
            )

            version, modules = verifier.load_runtime_release(runtime_home)

            self.assertEqual(version, "21.0.13.1")
            self.assertEqual(modules, verifier.REQUIRED_MODULES)
            outer_runtime = Path(directory) / "Contents/runtime"
            with self.assertRaises(verifier.VerificationError):
                verifier.load_runtime_release(outer_runtime)


class PluginManifestTests(unittest.TestCase):
    ACTIVATOR_CLASS = "net/bzzt/swift/mt940/Mt940Plugin.class"

    def write_plugin(self, directory: Path, manifest: str, include_activator: bool = True) -> Path:
        plugin_jar = directory / "mt940-3.7.6.jar"
        with zipfile.ZipFile(plugin_jar, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", manifest)
            if include_activator:
                archive.writestr(self.ACTIVATOR_CLASS, b"")
        return plugin_jar

    def valid_manifest(self, version: str = "2.25", activator: str = "net.bzzt.swift.mt940.Mt940Plugin") -> str:
        return (
            "Manifest-Version: 1.0\n"
            f"Plugin-Activator: {activator}\n"
            f"Plugin-Version: {version}\n"
        )

    def test_accepts_exact_interface_version_and_equivalent_decimal(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            for version in ("2.25", "2.250"):
                with self.subTest(version=version):
                    plugin = self.write_plugin(Path(directory), self.valid_manifest(version))
                    result = verifier.verify_plugin_jar(plugin)
                    self.assertEqual(result["pluginActivator"], "net.bzzt.swift.mt940.Mt940Plugin")

    def test_rejects_incompatible_version(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            plugin = self.write_plugin(Path(directory), self.valid_manifest("2.2501"))

            with self.assertRaises(verifier.VerificationError):
                verifier.verify_plugin_jar(plugin)

    def test_rejects_empty_or_missing_activator(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            for manifest in (
                self.valid_manifest(activator=""),
                "Manifest-Version: 1.0\nPlugin-Version: 2.25\n",
            ):
                with self.subTest(manifest=manifest):
                    plugin = self.write_plugin(Path(directory), manifest)
                    with self.assertRaises(verifier.VerificationError):
                        verifier.verify_plugin_jar(plugin)

    def test_rejects_missing_activator_class_and_non_finite_version(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            missing_class = self.write_plugin(Path(directory), self.valid_manifest(), include_activator=False)
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_plugin_jar(missing_class)

            invalid_manifest = self.write_plugin(
                Path(directory), self.valid_manifest().replace("2.25", "NaN")
            )
            with self.assertRaises(verifier.VerificationError):
                verifier.verify_plugin_jar(invalid_manifest)

    def test_manifest_parser_reads_only_main_attributes_and_continuations(self) -> None:
        manifest = (
            "Manifest-Version: 1.0\n"
            "Plugin-Version: 2.2\n"
            " 5\n"
            "Plugin-Activator: net.bzzt.swift.mt\n"
            " 940.Mt940Plugin\n"
            "\n"
            "Name: ignored\n"
            "Plugin-Version: 9.99\n"
        )
        attributes = verifier.parse_manifest_main_attributes(manifest)
        self.assertEqual(attributes["plugin-version"], "2.25")
        self.assertEqual(attributes["plugin-activator"], "net.bzzt.swift.mt940.Mt940Plugin")


class IsolationTests(unittest.TestCase):
    def test_isolated_environment_redirects_jvm_home_and_cache_into_temp_tree(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory) / "space home"
            home.mkdir()
            with mock.patch.dict(
                os.environ, {"_JAVA_OPTIONS": "-Dignored=true", "JDK_JAVA_OPTIONS": "-Dignored=true"}
            ):
                environment = verifier.isolated_environment(home)

            resolved_home = home.resolve()
            self.assertEqual(environment["HOME"], str(resolved_home))
            self.assertEqual(environment["USERPROFILE"], str(resolved_home))
            self.assertEqual(environment["XDG_CACHE_HOME"], str(resolved_home / ".cache"))
            self.assertEqual(environment["XDG_CONFIG_HOME"], str(resolved_home / ".config"))
            self.assertEqual(environment["TMPDIR"], str(resolved_home / "tmp"))
            self.assertEqual(environment["TEMP"], str(resolved_home / "tmp"))
            self.assertEqual(environment["TMP"], str(resolved_home / "tmp"))
            self.assertNotIn("_JAVA_OPTIONS", environment)
            self.assertNotIn("JDK_JAVA_OPTIONS", environment)
            options = environment["JAVA_TOOL_OPTIONS"]
            self.assertIn(f'-Duser.home="{resolved_home}"', options)
            self.assertIn(f'-Djavafx.cachedir="{resolved_home / "javafx-cache"}"', options)
            self.assertIn(f'-Djava.io.tmpdir="{resolved_home / "tmp"}"', options)
            self.assertIn("-Djava.awt.headless=true", options)
            self.assertIn("-Djava.security.manager=allow", options)
            self.assertTrue((resolved_home / "javafx-cache").is_dir())
            self.assertTrue((resolved_home / "tmp").is_dir())

    def test_quoted_jvm_option_only_quotes_when_needed(self) -> None:
        self.assertEqual(verifier.jvm_property("user.home", "/tmp/home"), "-Duser.home=/tmp/home")
        self.assertEqual(
            verifier.jvm_property("user.home", "/tmp/space home"),
            '-Duser.home="/tmp/space home"',
        )

    def test_isolated_environment_forces_in_memory_preferences_factory(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            environment = verifier.isolated_environment(Path(directory) / "home")
            self.assertIn(
                "-Djava.util.prefs.PreferencesFactory=jgnash.util.prefs.MapPreferencesFactory",
                environment["JAVA_TOOL_OPTIONS"],
            )

    def test_preference_sentinel_helper_and_probe_source_expect_isolation(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            path, data = verifier.write_preference_sentinel(home)
            self.assertEqual(path.read_bytes(), data)
            self.assertIn(b"smoke-sentinel", data)
            self.assertIn("prefsIsolated", verifier.FIRST_RUN_PROBE_SOURCE)
            self.assertIn("java.util.prefs.PreferencesFactory", verifier.FIRST_RUN_PROBE_SOURCE)

    def test_rejects_wrong_java_version(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            runtime_home = Path(directory)
            (runtime_home / "release").write_text(
                'JAVA_VERSION="17.0.1"\n'
                f'MODULES="{" ".join(sorted(verifier.REQUIRED_MODULES))}"\n',
                encoding="utf-8",
            )
            with self.assertRaises(verifier.VerificationError):
                verifier.load_runtime_release(runtime_home)


if __name__ == "__main__":
    unittest.main()
