"""Write CycloneDX inventories and checksums for the platform distribution ZIPs."""

from __future__ import annotations

import hashlib
import io
import json
import re
import sys
from pathlib import Path, PurePosixPath
from urllib.parse import quote
from zipfile import ZipFile

REPO_ROOT = Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(REPO_ROOT / "gradle"))
from archive_paths import (
    ArchivePathError,
    ArchivePathTracker,
    raw_entry_is_dir,
    raw_entry_name,
)

JAVAFX_MODULES = frozenset({"base", "controls", "fxml", "graphics", "media", "swing", "web"})
JAVAFX_CLASSIFIERS = frozenset({"linux", "win", "mac-aarch64"})
JAVAFX_JAR_PATTERN = re.compile(
    r"^javafx-(?P<module>[a-z]+)-(?P<version>[^-]+)-(?P<classifier>[A-Za-z0-9-]+)\.jar$"
)
TARGETS = (
    {"id": "linux-x64", "classifier": "linux", "windows": False},
    {"id": "windows-x64", "classifier": "win", "windows": True},
    {"id": "macos-aarch64", "classifier": "mac-aarch64", "windows": False},
)
REQUIRED_ROOT_DOCUMENTS = ("Manual.pdf", "changelog.adoc", "README.adoc", "README.html")
REQUIRED_SCRIPTS = ("bin/jgnash", "bin/jgnash.bat")
NATIVE_SUFFIXES = (".exe", ".dll", ".so", ".dylib")


def read_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def digest_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def write_text_ascii(path: Path, text: str, encoding: str = "ascii") -> None:
    with path.open("w", encoding=encoding, newline="\n") as stream:
        stream.write(text)


def repository_javafx_version() -> str:
    versions = REPO_ROOT / "gradle" / "libs.versions.toml"
    text = versions.read_text(encoding="utf-8")
    match = re.search(r'(?m)^javafx\s*=\s*"([^"]+)"\s*$', text)
    if match is None:
        raise ValueError(f"Unable to read the pinned JavaFX version from {versions}")
    return match.group(1)


def purl(ecosystem: str, name: str, version: str, group: str = "") -> str:
    namespace = f"{quote(group, safe='')}/" if group else ""
    return f"pkg:{ecosystem}/{namespace}{quote(name, safe='')}@{quote(version, safe='')}"


def cargo_runtime(metadata: dict) -> tuple[dict, list[dict], list[dict]]:
    root = metadata["resolve"]["root"]
    packages = {item["id"]: item for item in metadata["packages"]}
    graph = {node["id"]: node["deps"] for node in metadata["resolve"]["nodes"]}

    def ref(package_id: str) -> str:
        item = packages[package_id]
        return purl("cargo", item["name"], item["version"])

    visited = set()
    pending = [root]
    components = []
    dependencies = []
    while pending:
        package_id = pending.pop()
        if package_id in visited:
            continue
        visited.add(package_id)
        item = packages[package_id]
        if package_id != root:
            if item["source"] != "registry+https://github.com/rust-lang/crates.io-index":
                raise ValueError(f"Unsupported Cargo dependency source for {item['name']}")
            components.append({
                "type": "library", "name": item["name"], "version": item["version"],
                "bom-ref": ref(package_id), "purl": ref(package_id),
            })
        runtime = {dep["pkg"] for dep in graph[package_id]
                   if any(kind["kind"] is None for kind in dep["dep_kinds"])}
        pending.extend(runtime)
        dependencies.append({"ref": ref(package_id), "dependsOn": sorted(map(ref, runtime))})

    launcher = packages[root]
    return {"bom-ref": ref(root), "version": launcher["version"]}, components, dependencies


def index_jars(gradle: dict) -> dict[str, dict]:
    jars: dict[str, dict] = {}
    for item in gradle["jars"]:
        filename = Path(item["file"]).name
        existing = jars.get(filename)
        if existing is not None and existing != item:
            raise ValueError(f"Ambiguous Gradle artifact name: {filename}")
        jars[filename] = item
    return jars


def target_jars(
    jars: dict[str, dict], classifier: str, javafx_version: str | None = None
) -> tuple[set[str], set[str]]:
    if javafx_version is None:
        javafx_version = repository_javafx_version()
    non_javafx = {name for name in jars if not name.startswith("javafx-")}
    javafx: dict[str, str] = {}
    for name, item in jars.items():
        if not name.startswith("javafx-"):
            continue
        match = JAVAFX_JAR_PATTERN.fullmatch(name)
        if match is None:
            raise ValueError(f"Unexpected JavaFX artifact name in inventory: {name}")
        module = match.group("module")
        if module not in JAVAFX_MODULES:
            raise ValueError(f"Unexpected JavaFX module in inventory: {name}")
        if match.group("classifier") not in JAVAFX_CLASSIFIERS:
            raise ValueError(f"Unexpected JavaFX classifier in inventory: {name}")
        if match.group("version") != javafx_version or item["version"] != javafx_version:
            raise ValueError(
                f"JavaFX artifact version mismatch for {name}: expected {javafx_version}, "
                f"found {item['version']}"
            )
        if item["name"] != f"javafx-{module}" or item["group"] != "org.openjfx":
            raise ValueError(f"Unexpected JavaFX artifact identity in inventory: {name}")
        if match.group("classifier") != classifier:
            continue
        if module in javafx:
            raise ValueError(f"Duplicate JavaFX module for {classifier}: {module}")
        javafx[module] = name
    if set(javafx) != JAVAFX_MODULES:
        missing = sorted(JAVAFX_MODULES - set(javafx))
        raise ValueError(f"Missing JavaFX classifier JARs for {classifier}: {missing}")
    return non_javafx, set(javafx.values())


def verify_app_jar_has_no_downloader(data: bytes, jail_name: str) -> None:
    try:
        with ZipFile(io.BytesIO(data)) as jar:
            names = jar.namelist()
    except Exception as error:
        raise ValueError(f"Unable to read bundled application JAR {jail_name}: {error}") from error
    for name in names:
        if name.startswith("jgnash/bootloader/") or name.endswith("bootloader.properties"):
            raise ValueError(f"Runtime JavaFX downloader content remains in {jail_name}: {name}")


def verify_start_script_text(
    name: str,
    text: str,
    expected_lib_jars: set[str],
    pattern: str,
    separator: str,
    *,
    allow_wildcard: bool = False,
) -> None:
    match = re.search(pattern, text, re.MULTILINE)
    if match is None:
        raise ValueError(f"Start script has no classpath definition: {name}")
    raw = match.group(1).strip()
    normalized = raw.replace("\\", "/").replace("%APP_HOME%", "$APP_HOME")
    if allow_wildcard and normalized.strip('"') == "$APP_HOME/lib/*":
        return
    entries = [part.strip() for part in raw.split(separator) if part.strip()]
    expected = {f"$APP_HOME/lib/{jar_name}" for jar_name in expected_lib_jars}
    actual = {
        entry.replace("\\", "/").replace("%APP_HOME%", "$APP_HOME")
        for entry in entries
    }
    if actual != expected:
        missing = sorted(expected - actual)
        extra = sorted(actual - expected)
        raise ValueError(f"Start script {name} classpath mismatch; missing={missing} extra={extra}")


def inventory_zip(
    archive: Path,
    target: dict,
    version: str,
    jars: dict[str, dict],
    cargo: dict,
    launcher: Path,
    javafx_version: str | None = None,
) -> dict:
    root_ref = archive.name
    root_directory = f"jGnash-{version}-{target['id']}"
    non_javafx, target_javafx = target_jars(jars, target["classifier"], javafx_version)
    plugin_name = f"mt940-{version}.jar"
    app_jar_name = f"jgnash-fx-{version}.jar"
    if plugin_name not in non_javafx:
        raise ValueError(f"Gradle inventory is missing the shipped plugin {plugin_name}")
    if app_jar_name not in non_javafx:
        raise ValueError(f"Gradle inventory is missing the application JAR {app_jar_name}")
    plugin_item = jars[plugin_name]
    if plugin_item["name"] != "mt940":
        raise ValueError(f"Unexpected plugin artifact identity: {plugin_item['name']}")
    expected_lib_jars = (non_javafx - {plugin_name}) | target_javafx
    expected_jar_paths = {f"lib/{name}": jars[name] for name in expected_lib_jars}
    plugin_path = f"plugins/{plugin_name}"
    expected_jar_paths[plugin_path] = plugin_item
    expected_jar_digests = {
        relative: sha256(Path(item["file"])) for relative, item in expected_jar_paths.items()
    }

    launcher_component, cargo_components, cargo_dependencies = cargo_runtime(cargo)
    components: list[dict] = list(cargo_components) if target["windows"] else []
    dependencies: list[dict] = list(cargo_dependencies) if target["windows"] else []

    tracker = ArchivePathTracker()
    relative_paths: set[str] = set()
    bundled_refs: list[str] = []
    seen_jar_paths: set[str] = set()
    entry_modes: dict[str, int] = {}
    script_texts: dict[str, str] = {}
    with ZipFile(archive) as bundle:
        infos = bundle.infolist()
        for info in infos:
            name = raw_entry_name(info)
            is_dir = raw_entry_is_dir(info)
            try:
                parts = tracker.add(name, directory=is_dir)
            except ArchivePathError as error:
                raise ValueError(str(error)) from error
            if parts[0] != root_directory:
                raise ValueError(f"Unexpected ZIP top-level entry: {name}")
            if is_dir:
                continue
            if len(parts) < 2:
                raise ValueError(f"Unexpected ZIP entry: {name}")
            relative = PurePosixPath(*parts[1:])
            relative_text = relative.as_posix()
            if "bootloader" in relative_text.lower():
                raise ValueError(f"Unexpected bootloader content in ZIP: {name}")
            if relative_text in relative_paths:
                raise ValueError(f"Duplicate relative ZIP entry: {relative_text}")
            relative_paths.add(relative_text)
            entry_modes[relative_text] = (info.external_attr >> 16) & 0o777
            with bundle.open(info) as stream:
                data = stream.read()
            if not target["windows"] and relative_text in ("jGnash", "bin/jgnash"):
                if b"\r" in data:
                    raise ValueError(
                        f"{target['id']} ZIP Unix entry point {relative_text} contains "
                        "CR characters; LF line endings are required"
                    )
                if not data.startswith(b"#!"):
                    raise ValueError(
                        f"{target['id']} ZIP Unix entry point {relative_text} is missing a shebang"
                    )
            if relative_text in REQUIRED_SCRIPTS:
                script_texts[relative_text] = data.decode("utf-8")
            digest = digest_bytes(data)
            component = {
                "type": "file",
                "name": relative_text,
                "bom-ref": name,
            }
            relative_lower = relative_text.lower()
            if relative_lower.endswith(".jar"):
                item = expected_jar_paths.get(relative_text)
                if item is None:
                    raise ValueError(
                        f"{target['id']} ZIP contains a JAR at an unexpected path: {relative_text}"
                    )
                if relative_text in seen_jar_paths:
                    raise ValueError(f"Duplicate JAR path in ZIP: {relative_text}")
                if expected_jar_digests[relative_text] != digest:
                    raise ValueError(
                        f"ZIP JAR does not match a resolved Gradle artifact: {relative_text}"
                    )
                component.update(
                    type="library", group=item["group"], name=item["name"], version=item["version"],
                    purl=purl("maven", item["name"], item["version"], item["group"]),
                )
                seen_jar_paths.add(relative_text)
                if relative_text == f"lib/{app_jar_name}":
                    verify_app_jar_has_no_downloader(data, relative_text)
            elif relative_text.startswith("lib/") or relative_text.startswith("plugins/"):
                raise ValueError(
                    f"{target['id']} ZIP contains a non-JAR entry in a runtime directory: "
                    f"{relative_text}"
                )
            elif relative_text == "jGnash.exe":
                if not target["windows"]:
                    raise ValueError(f"Windows launcher found in {target['id']} ZIP: {relative_text}")
                if sha256(launcher) != digest:
                    raise ValueError("ZIP launcher does not match the Cargo build output")
                component.update(launcher_component, type="application", name="jGnash.exe")
            elif relative_text == "jGnash":
                if target["windows"]:
                    raise ValueError("Windows ZIP must not contain the Unix launcher script")
            elif relative_lower.endswith(NATIVE_SUFFIXES):
                raise ValueError(f"Unrecognized native component in ZIP: {relative_text}")
            component["hashes"] = [{"alg": "SHA-256", "content": digest}]
            components.append(component)
            bundled_refs.append(component["bom-ref"])

    missing_jars = sorted(set(expected_jar_paths) - seen_jar_paths)
    extra_jars = sorted(seen_jar_paths - set(expected_jar_paths))
    if missing_jars or extra_jars:
        raise ValueError(
            f"{target['id']} ZIP JAR path set mismatch; missing={missing_jars} extra={extra_jars}"
        )

    for document in REQUIRED_ROOT_DOCUMENTS:
        if document not in relative_paths:
            raise ValueError(f"{target['id']} ZIP is missing required document {document}")
    for script in REQUIRED_SCRIPTS:
        if script not in relative_paths:
            raise ValueError(f"{target['id']} ZIP is missing required start script {script}")
    if plugin_path not in relative_paths:
        raise ValueError(f"{target['id']} ZIP is missing the shipped mt940 plugin")
    if target["windows"]:
        if "jGnash.exe" not in relative_paths:
            raise ValueError("Windows ZIP is missing jGnash.exe")
    else:
        if "jGnash" not in relative_paths:
            raise ValueError(f"{target['id']} ZIP is missing the Unix launcher script")
        if not entry_modes["jGnash"] & 0o111 or not entry_modes["bin/jgnash"] & 0o111:
            raise ValueError(f"{target['id']} ZIP launcher scripts are not executable")

    verify_start_script_text(
        "bin/jgnash", script_texts["bin/jgnash"], expected_lib_jars, r"^CLASSPATH=(.+)$", ":"
    )
    verify_start_script_text(
        "bin/jgnash.bat", script_texts["bin/jgnash.bat"], expected_lib_jars,
        r"^set CLASSPATH=(.+)$", ";", allow_wildcard=True
    )

    return {
        "bomFormat": "CycloneDX", "specVersion": "1.6", "version": 1,
        "metadata": {"component": {
            "type": "application", "name": "jGnash", "version": version, "bom-ref": root_ref,
            "hashes": [{"alg": "SHA-256", "content": sha256(archive)}],
        }},
        "components": sorted(components, key=lambda item: item["bom-ref"]),
        "dependencies": sorted(
            dependencies + [{"ref": root_ref, "dependsOn": sorted(bundled_refs)}],
            key=lambda item: item["ref"],
        ),
    }


def main() -> None:
    output, gradle_inventory, cargo_metadata, launcher = map(Path, sys.argv[1:])
    gradle = read_json(gradle_inventory)
    version = gradle["version"]
    javafx_version = repository_javafx_version()
    jars = index_jars(gradle)
    cargo = read_json(cargo_metadata)
    expected_archives = {
        f"jgnash-{version}-{target['id']}-bin.zip": target for target in TARGETS
    }
    present = {path.name for path in output.glob("jgnash-*-bin.zip")}
    if present != set(expected_archives):
        raise SystemExit(
            f"Expected release ZIPs {sorted(expected_archives)}, found {sorted(present)}"
        )
    for archive_name, target in expected_archives.items():
        archive = output / archive_name
        bom = inventory_zip(
            archive, target, version, jars, cargo, launcher, javafx_version=javafx_version
        )
        digest = bom["metadata"]["component"]["hashes"][0]["content"]
        write_text_ascii(archive.with_suffix(".zip.sha256"), f"{digest}  {archive.name}\n")
        write_text_ascii(
            archive.with_suffix(".cdx.json"), json.dumps(bom, indent=2) + "\n", "utf-8"
        )
        print(f"Verified {len(bom['components'])} SBOM components against {archive.name}")


if __name__ == "__main__":
    main()
