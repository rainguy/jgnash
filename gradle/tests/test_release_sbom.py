#!/usr/bin/env python3
"""Unit tests for .github/security/release-sbom.py."""

from __future__ import annotations

import hashlib
import importlib.util
import io
import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

from unicode_archive_cases import UNICODE_COLLISIONS
from win32_archive_cases import WIN32_UNEXTRACTABLE_PATHS

SCRIPT_PATH = Path(__file__).resolve().parent.parent.parent / ".github" / "security" / "release-sbom.py"
SPEC = importlib.util.spec_from_file_location("release_sbom", SCRIPT_PATH)
assert SPEC is not None and SPEC.loader is not None
sbom = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = sbom
SPEC.loader.exec_module(sbom)

VERSION = "3.7.8"
JAVAFX_VERSION = "21.0.12"
MODULES = ("base", "controls", "fxml", "graphics", "media", "swing", "web")
CLASSIFIERS = {"linux-x64": "linux", "windows-x64": "win", "macos-aarch64": "mac-aarch64"}


def zip_bytes(entries: dict[str, bytes]) -> bytes:
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w") as archive:
        for name, data in entries.items():
            archive.writestr(name, data)
    return stream.getvalue()


def add_entry(archive: zipfile.ZipFile, name: str, data: bytes, mode: int = 0o644) -> None:
    info = zipfile.ZipInfo(name)
    # ZipInfo sanitizes os.sep to "/" on Windows; keep the exact raw entry name
    # so backend separator cases are exercised on every host.
    info.filename = name
    info.orig_filename = name
    info.external_attr = (0o100000 | mode) << 16
    archive.writestr(info, data)


def start_script(jars: list[str], *, windows: bool) -> str:
    if windows:
        entries = ";".join(f"$APP_HOME\\lib\\{jar}" for jar in jars)
        return f"set CLASSPATH={entries}\r\n"
    entries = ":".join(f"$APP_HOME/lib/{jar}" for jar in jars)
    return f"CLASSPATH={entries}\n"


def cargo_metadata() -> dict:
    return {
        "packages": [
            {"id": "root", "name": "jgnash-launcher", "version": "1.0.0", "source": None},
            {
                "id": "serde",
                "name": "serde",
                "version": "1.0.0",
                "source": "registry+https://github.com/rust-lang/crates.io-index",
            },
            {
                "id": "devtool",
                "name": "devtool",
                "version": "0.1.0",
                "source": "registry+https://github.com/rust-lang/crates.io-index",
            },
        ],
        "resolve": {
            "root": "root",
            "nodes": [
                {
                    "id": "root",
                    "deps": [
                        {"pkg": "serde", "dep_kinds": [{"kind": None}]},
                        {"pkg": "devtool", "dep_kinds": [{"kind": "dev"}]},
                    ],
                },
                {"id": "serde", "deps": []},
                {"id": "devtool", "deps": []},
            ],
        },
    }


class Fixture:
    def __init__(self, workspace: Path, *, dirty_app_jar: bool = False) -> None:
        self.workspace = workspace
        self.app_entries = {"jgnash/app/jGnash.class": b"clean"}
        if dirty_app_jar:
            self.app_entries["jgnash/bootloader/BootLoader.class"] = b"dirty"
        self.app_bytes = zip_bytes(self.app_entries)
        self.items: list[dict] = []
        self.jars_dir = workspace / "jars"
        self.jars_dir.mkdir(parents=True, exist_ok=True)
        self.add(f"jgnash-fx-{VERSION}.jar", "jgnash", "jgnash-fx", VERSION, self.app_bytes)
        self.add("jgnash-core-1.0.jar", "jgnash", "jgnash-core", "1.0", b"core")
        self.add(f"mt940-{VERSION}.jar", "jgnash", "mt940", VERSION, b"plugin")
        for classifier in CLASSIFIERS.values():
            for module in MODULES:
                self.add(
                    f"javafx-{module}-{JAVAFX_VERSION}-{classifier}.jar",
                    "org.openjfx",
                    f"javafx-{module}",
                    JAVAFX_VERSION,
                    f"{module}-{classifier}".encode("ascii"),
                )
        self.launcher = workspace / "jGnash.exe"
        self.launcher.write_bytes(b"launcher-binary")
        self.gradle = {"version": VERSION, "jars": self.items}

    def add(self, filename: str, group: str, name: str, version: str, data: bytes) -> None:
        path = self.jars_dir / filename
        path.write_bytes(data)
        self.items.append(
            {"file": str(path), "group": group, "name": name, "version": version}
        )

    def jars(self) -> dict[str, dict]:
        return sbom.index_jars(self.gradle)

    def create_zip(
        self,
        target_id: str,
        *,
        root_directory: str | None = None,
        lib_names: list[str] | None = None,
        classpath: list[str] | None = None,
        launcher_mode: int = 0o755,
        launcher_bytes: bytes | None = None,
        include_windows_launcher: bool | None = None,
        include_unix_launcher: bool | None = None,
        extra_entries: dict[str, bytes] | None = None,
        unix_launcher_data: bytes = b"#!/bin/sh\n",
        unix_start_script_text: str | None = None,
    ) -> Path:
        classifier = CLASSIFIERS[target_id]
        windows = target_id == "windows-x64"
        root = root_directory or f"jGnash-{VERSION}-{target_id}"
        jars = self.jars()
        _, javafx = sbom.target_jars(jars, classifier)
        default_lib = sorted(
            name
            for name in jars
            if name != f"mt940-{VERSION}.jar"
            and (not name.startswith("javafx-") or name in javafx)
        )
        lib = default_lib if lib_names is None else lib_names
        archive = self.workspace / f"jgnash-{VERSION}-{target_id}-bin.zip"
        with zipfile.ZipFile(archive, "w") as bundle:
            for name in lib:
                bundle.writestr(f"{root}/lib/{name}", Path(jars[name]["file"]).read_bytes())
            bundle.writestr(f"{root}/plugins/mt940-{VERSION}.jar", b"plugin")
            for document in sbom.REQUIRED_ROOT_DOCUMENTS:
                bundle.writestr(f"{root}/{document}", b"document")
            unix_script = unix_start_script_text if unix_start_script_text is not None else (
                "#!/bin/sh\n" + start_script(classpath or lib, windows=False)
            )
            add_entry(bundle, f"{root}/bin/jgnash", unix_script.encode("utf-8"), 0o755)
            add_entry(bundle, f"{root}/bin/jgnash.bat", start_script(classpath or lib, windows=True).encode("utf-8"))
            if include_unix_launcher is None:
                include_unix_launcher = not windows
            if include_windows_launcher is None:
                include_windows_launcher = windows
            if include_unix_launcher:
                add_entry(bundle, f"{root}/jGnash", unix_launcher_data, launcher_mode)
            if include_windows_launcher:
                data = self.launcher.read_bytes() if launcher_bytes is None else launcher_bytes
                add_entry(bundle, f"{root}/jGnash.exe", data)
            for name, data in (extra_entries or {}).items():
                add_entry(bundle, f"{root}/{name}", data)
        return archive

    def target(self, target_id: str) -> dict:
        return next(item for item in sbom.TARGETS if item["id"] == target_id)


class InventoryTests(unittest.TestCase):
    def test_inventories_valid_linux_and_windows_zips(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            fixture = Fixture(Path(directory))
            for target_id in ("linux-x64", "windows-x64", "macos-aarch64"):
                with self.subTest(target=target_id):
                    archive = fixture.create_zip(target_id)
                    bom = sbom.inventory_zip(
                        archive, fixture.target(target_id), VERSION,
                        fixture.jars(), cargo_metadata(), fixture.launcher,
                    )
                    root_ref = archive.name
                    self.assertEqual(bom["bomFormat"], "CycloneDX")
                    self.assertEqual(bom["specVersion"], "1.6")
                    root = bom["metadata"]["component"]
                    self.assertEqual(
                        root["hashes"][0]["content"],
                        hashlib.sha256(archive.read_bytes()).hexdigest(),
                    )
                    names = {component["name"] for component in bom["components"]}
                    self.assertIn("jgnash-fx", names)
                    self.assertIn("bin/jgnash", names)
                    self.assertEqual(
                        any(component.get("name") == "jGnash.exe" for component in bom["components"]),
                        target_id == "windows-x64",
                    )
                    cargo_components = [
                        component for component in bom["components"]
                        if component.get("purl", "").startswith("pkg:cargo/")
                    ]
                    self.assertEqual(len(cargo_components), 1 if target_id == "windows-x64" else 0)
                    root_deps = next(
                        item for item in bom["dependencies"] if item["ref"] == root_ref
                    )
                    self.assertIn(f"{root_ref}", root_deps["ref"])
                    bundled = len(bom["components"]) - (1 if target_id == "windows-x64" else 0)
                    self.assertEqual(len(root_deps["dependsOn"]), bundled)

    def test_rejects_foreign_or_missing_javafx_jars(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            fixture = Fixture(Path(directory))
            jars = fixture.jars()
            _, linux_fx = sbom.target_jars(jars, "linux")
            foreign = sorted(linux_fx)
            foreign[0] = foreign[0].replace("-linux.jar", "-win.jar")
            archive = fixture.create_zip("linux-x64", lib_names=sorted(
                set(name for name in jars if not name.startswith("javafx-") and name != f"mt940-{VERSION}.jar")
                | set(foreign)
            ))
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("linux-x64"), VERSION,
                    jars, cargo_metadata(), fixture.launcher,
                )

        with tempfile.TemporaryDirectory() as directory:
            fixture = Fixture(Path(directory))
            jars = fixture.jars()
            without_web = [
                name for name in jars
                if name != f"javafx-web-{JAVAFX_VERSION}-linux.jar"
                and name != f"mt940-{VERSION}.jar"
                and (not name.startswith("javafx-") or name.endswith("-linux.jar"))
            ]
            archive = fixture.create_zip("linux-x64", lib_names=sorted(without_web))
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("linux-x64"), VERSION,
                    jars, cargo_metadata(), fixture.launcher,
                )

    def test_rejects_bootloader_entries_and_dirty_application_jar(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            fixture = Fixture(Path(directory))
            archive = fixture.create_zip(
                "linux-x64",
                extra_entries={"bootloader/config.properties": b"x"},
            )
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("linux-x64"), VERSION,
                    fixture.jars(), cargo_metadata(), fixture.launcher,
                )

        with tempfile.TemporaryDirectory() as directory:
            fixture = Fixture(Path(directory), dirty_app_jar=True)
            archive = fixture.create_zip("linux-x64")
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("linux-x64"), VERSION,
                    fixture.jars(), cargo_metadata(), fixture.launcher,
                )

    def test_rejects_start_script_mismatch_and_bad_launchers(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            fixture = Fixture(Path(directory))
            jars = fixture.jars()
            _, linux_fx = sbom.target_jars(jars, "linux")
            lib = sorted(linux_fx)
            archive = fixture.create_zip("linux-x64", lib_names=lib, classpath=lib[:-1])
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("linux-x64"), VERSION,
                    jars, cargo_metadata(), fixture.launcher,
                )

            archive = fixture.create_zip("linux-x64", include_unix_launcher=False)
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("linux-x64"), VERSION,
                    jars, cargo_metadata(), fixture.launcher,
                )

        with tempfile.TemporaryDirectory() as directory:
            fixture = Fixture(Path(directory))
            jars = fixture.jars()
            archive = fixture.create_zip("linux-x64", include_windows_launcher=True)
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("linux-x64"), VERSION,
                    jars, cargo_metadata(), fixture.launcher,
                )
            archive = fixture.create_zip("windows-x64", launcher_bytes=b"wrong")
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("windows-x64"), VERSION,
                    jars, cargo_metadata(), fixture.launcher,
                )
            archive = fixture.create_zip(
                "windows-x64", include_windows_launcher=False, include_unix_launcher=False,
            )
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("windows-x64"), VERSION,
                    jars, cargo_metadata(), fixture.launcher,
                )

    def test_windows_start_script_accepts_wildcard_only(self) -> None:
        jars = {"jgnash-fx-3.7.8.jar", "jgnash-core-1.0.jar"}
        sbom.verify_start_script_text(
            "bin/jgnash.bat",
            "set CLASSPATH=%APP_HOME%\\lib\\*\r\n",
            jars,
            r"^set CLASSPATH=(.+)$",
            ";",
            allow_wildcard=True,
        )
        with self.assertRaises(ValueError):
            sbom.verify_start_script_text(
                "bin/jgnash.bat",
                "set CLASSPATH=%APP_HOME%\\lib\\*\r\n",
                jars,
                r"^set CLASSPATH=(.+)$",
                ";",
            )

    def test_rejects_non_executable_unix_launcher(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            fixture = Fixture(Path(directory))
            archive = fixture.create_zip("linux-x64", launcher_mode=0o644)
            with self.assertRaises(ValueError):
                sbom.inventory_zip(
                    archive, fixture.target("linux-x64"), VERSION,
                    fixture.jars(), cargo_metadata(), fixture.launcher,
                )


    def test_rejects_misplaced_extra_and_case_variant_jars(self) -> None:
        cases = (
            {"lib/extra.jar": b"x"},
            {"lib/extra.JAR": b"x"},
            {"plugins/jgnash-core-1.0.jar": b"x"},
            {"lib/nested/jgnash-core-1.0.jar": b"x"},
            {"lib/mt940-3.7.8.jar": b"plugin"},
            {"lib/javafx-base-21.0.13-linux.jar": b"x"},
            {"readme.adoc": b"duplicate"},
            {"../escape.txt": b"x"},
            {"lib/../escape.txt": b"x"},
        )
        for extra in cases:
            with self.subTest(extra=extra), tempfile.TemporaryDirectory() as directory:
                fixture = Fixture(Path(directory))
                archive = fixture.create_zip("linux-x64", extra_entries=extra)
                with self.assertRaises(ValueError):
                    sbom.inventory_zip(
                        archive, fixture.target("linux-x64"), VERSION,
                        fixture.jars(), cargo_metadata(), fixture.launcher,
                    )

    def test_rejects_windows_separators_and_drive_paths(self) -> None:
        for entry in ("lib\\jgnash-core-1.0.jar", "C:/evil.txt", "/absolute.txt"):
            with self.subTest(entry=entry), tempfile.TemporaryDirectory() as directory:
                fixture = Fixture(Path(directory))
                archive = fixture.create_zip("linux-x64", extra_entries={entry: b"x"})
                with self.assertRaises(ValueError) as caught:
                    sbom.inventory_zip(
                        archive, fixture.target("linux-x64"), VERSION,
                        fixture.jars(), cargo_metadata(), fixture.launcher,
                    )
                if "\\" in entry:
                    self.assertIn("backslash separator", str(caught.exception))

    def test_rejects_win32_ambiguous_and_nested_entries(self) -> None:
        cases = (
            ({"lib/README.": b"x"}, "trailing dot or space"),
            ({"lib/README ": b"x"}, "trailing dot or space"),
            ({"lib/CON": b"x"}, "Windows reserved device name"),
            ({"lib/con.txt": b"x"}, "Windows reserved device name"),
            ({"lib/COM1.log": b"x"}, "Windows reserved device name"),
            ({"lib/LPT9": b"x"}, "Windows reserved device name"),
            ({"lib/NUL/data": b"x"}, "Windows reserved device name"),
            ({"data/file.txt": b"x", "data/file.txt/nested.txt": b"x"}, "nested under file entry"),
            ({"data/file.txt/nested.txt": b"x", "data/file.txt": b"x"}, "conflicts with nested entry"),
        )
        for extra_entries, message in cases:
            with self.subTest(extra_entries=extra_entries), tempfile.TemporaryDirectory() as directory:
                fixture = Fixture(Path(directory))
                archive = fixture.create_zip("linux-x64", extra_entries=extra_entries)
                with self.assertRaises(ValueError) as caught:
                    sbom.inventory_zip(
                        archive, fixture.target("linux-x64"), VERSION,
                        fixture.jars(), cargo_metadata(), fixture.launcher,
                    )
                self.assertIn(message, str(caught.exception))

    def test_rejects_win32_unextractable_entries(self) -> None:
        for entry, message in WIN32_UNEXTRACTABLE_PATHS:
            with self.subTest(entry=entry), tempfile.TemporaryDirectory() as directory:
                fixture = Fixture(Path(directory))
                target = "windows-x64"
                archive = fixture.create_zip(target, extra_entries={entry: b"data"})
                with self.assertRaisesRegex(ValueError, message):
                    sbom.inventory_zip(
                        archive, fixture.target(target), VERSION,
                        fixture.jars(), cargo_metadata(), fixture.launcher,
                    )

    def test_rejects_unicode_normalization_collisions(self) -> None:
        for first, second, message in UNICODE_COLLISIONS:
            with self.subTest(first=first, second=second), tempfile.TemporaryDirectory() as directory:
                fixture = Fixture(Path(directory))
                target = "macos-aarch64"
                archive = fixture.create_zip(target, extra_entries={first: b"one", second: b"two"})
                with self.assertRaisesRegex(ValueError, message):
                    sbom.inventory_zip(
                        archive, fixture.target(target), VERSION,
                        fixture.jars(), cargo_metadata(), fixture.launcher,
                    )

    def test_rejects_crlf_and_shebang_less_unix_entry_points(self) -> None:
        cases = (
            {"unix_launcher_data": b"#!/usr/bin/env sh\r\nexec \"$0\"\r\n"},
            {"unix_start_script_text": "#!/bin/sh\r\nCLASSPATH=$APP_HOME/lib/x.jar\r\n"},
            {"unix_launcher_data": b"echo no shebang\n"},
        )
        for options in cases:
            with self.subTest(options=options), tempfile.TemporaryDirectory() as directory:
                fixture = Fixture(Path(directory))
                archive = fixture.create_zip("linux-x64", **options)
                with self.assertRaises(ValueError):
                    sbom.inventory_zip(
                        archive, fixture.target("linux-x64"), VERSION,
                        fixture.jars(), cargo_metadata(), fixture.launcher,
                    )


class ArchivePathTests(unittest.TestCase):
    def test_raw_entry_name_prefers_stored_name_over_sanitized_filename(self) -> None:
        info = zipfile.ZipInfo("root/README.adoc")
        info.orig_filename = "root\\README.adoc"
        info.filename = "root/README.adoc"
        self.assertEqual(sbom.raw_entry_name(info), "root\\README.adoc")
        self.assertFalse(sbom.raw_entry_is_dir(info))

    def test_rejects_ambiguous_paths_and_case_collisions(self) -> None:
        tracker = sbom.ArchivePathTracker()
        tracker.add("root/lib/file.jar")
        with self.assertRaises(ValueError):
            tracker.add("root/lib/FILE.jar")
        for bad in (
            "root\\file", "C:evil", "/root/file", "root/./file", "root//file", "",
            "root/README.", "root/README ", "root/CON", "root/con.txt", "root/COM1.log",
            "root/LPT9", "root/NUL/data",
        ):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                sbom.ArchivePathTracker().add(bad)
        for names in (
            ("root/lib/evil.jar", "root/lib/evil.jar/nested.jar"),
            ("root/lib/evil.jar/nested.jar", "root/lib/evil.jar"),
        ):
            tracker = sbom.ArchivePathTracker()
            tracker.add(names[0])
            with self.assertRaises(ValueError):
                tracker.add(names[1])


class InventoryModelTests(unittest.TestCase):
    def test_target_jars_requires_every_module_for_classifier(self) -> None:
        jars = {
            f"javafx-{module}-{JAVAFX_VERSION}-linux.jar": {
                "file": f"/tmp/javafx-{module}-{JAVAFX_VERSION}-linux.jar",
                "group": "org.openjfx",
                "name": f"javafx-{module}",
                "version": JAVAFX_VERSION,
            }
            for module in MODULES
        }
        _, selected = sbom.target_jars(jars, "linux")
        self.assertEqual(len(selected), len(MODULES))

        missing = dict(jars)
        del missing[f"javafx-web-{JAVAFX_VERSION}-linux.jar"]
        with self.assertRaises(ValueError):
            sbom.target_jars(missing, "linux")

        duplicate = dict(jars)
        duplicate[f"javafx-base-21.0.13-linux.jar"] = {
            "file": "/tmp/javafx-base-21.0.13-linux.jar",
            "group": "org.openjfx",
            "name": "javafx-base",
            "version": "21.0.13",
        }
        with self.assertRaises(ValueError):
            sbom.target_jars(duplicate, "linux")

    def test_index_jars_rejects_ambiguous_basenames(self) -> None:
        gradle = {"jars": [
            {"file": "/a/foo.jar", "group": "g", "name": "foo", "version": "1"},
            {"file": "/b/foo.jar", "group": "g", "name": "foo", "version": "1"},
        ]}
        with self.assertRaises(ValueError):
            sbom.index_jars(gradle)

    def test_cargo_runtime_uses_only_runtime_dependencies(self) -> None:
        launcher, components, dependencies = sbom.cargo_runtime(cargo_metadata())
        self.assertEqual(launcher["version"], "1.0.0")
        self.assertEqual([item["name"] for item in components], ["serde"])
        root = next(item for item in dependencies if item["ref"] == launcher["bom-ref"])
        self.assertEqual(root["dependsOn"], ["pkg:cargo/serde@1.0.0"])

        unsupported = cargo_metadata()
        unsupported["packages"][1]["source"] = "git+https://example.com/serde"
        with self.assertRaises(ValueError):
            sbom.cargo_runtime(unsupported)

    def test_purl_escapes_group_and_version(self) -> None:
        self.assertEqual(
            sbom.purl("maven", "jgnash core", "1.0+1", "org.example"),
            "pkg:maven/org.example/jgnash%20core@1.0%2B1",
        )


class MainTests(unittest.TestCase):
    def test_writes_checksums_and_sboms_and_rejects_unexpected_zips(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            workspace = Path(directory)
            fixture = Fixture(workspace)
            output = workspace / "release-artifacts"
            output.mkdir()
            gradle_path = workspace / "inventory.json"
            gradle_path.write_text(json.dumps(fixture.gradle), encoding="utf-8")
            cargo_path = workspace / "cargo.json"
            cargo_path.write_text(json.dumps(cargo_metadata()), encoding="utf-8")
            for target_id in CLASSIFIERS:
                archive = fixture.create_zip(target_id)
                archive.replace(output / archive.name)

            argv = [
                "release-sbom.py", str(output), str(gradle_path),
                str(cargo_path), str(fixture.launcher),
            ]
            with mock.patch.object(sys, "argv", argv):
                sbom.main()

            for target_id in CLASSIFIERS:
                archive = output / f"jgnash-{VERSION}-{target_id}-bin.zip"
                digest = hashlib.sha256(archive.read_bytes()).hexdigest()
                checksum = archive.with_suffix(".zip.sha256").read_text(encoding="ascii")
                self.assertEqual(checksum, f"{digest}  {archive.name}\n")
                document = json.loads(archive.with_suffix(".cdx.json").read_text(encoding="utf-8"))
                self.assertEqual(
                    document["metadata"]["component"]["hashes"][0]["content"], digest
                )

            (output / "jgnash-3.7.8-extra-bin.zip").write_bytes(b"")
            with self.assertRaises(SystemExit), mock.patch.object(sys, "argv", argv):
                sbom.main()


if __name__ == "__main__":
    unittest.main()
