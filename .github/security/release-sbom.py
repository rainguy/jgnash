"""Write CycloneDX inventories and checksums for the platform distribution ZIPs."""

import hashlib
import io
import json
import re
import sys
from pathlib import Path, PurePosixPath
from urllib.parse import quote
from zipfile import ZipFile

JAVAFX_MODULES = frozenset({"base", "controls", "fxml", "graphics", "media", "swing", "web"})
TARGETS = (
    {"id": "linux-x64", "classifier": "linux", "windows": False},
    {"id": "windows-x64", "classifier": "win", "windows": True},
    {"id": "macos-aarch64", "classifier": "mac-aarch64", "windows": False},
)
REQUIRED_ROOT_DOCUMENTS = ("Manual.pdf", "changelog.adoc", "README.adoc", "README.html")
REQUIRED_SCRIPTS = ("bin/jgnash", "bin/jgnash.bat")
NATIVE_SUFFIXES = {".exe", ".dll", ".so", ".dylib"}


def read_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def sha256(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def digest_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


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


def target_jars(jars: dict[str, dict], classifier: str) -> tuple[set[str], set[str]]:
    non_javafx = {name for name in jars if not name.startswith("javafx-")}
    javafx: dict[str, str] = {}
    for name, item in jars.items():
        if not name.startswith("javafx-"):
            continue
        suffix = f"-{item['version']}-{classifier}.jar"
        if not name.endswith(suffix):
            continue
        module = name[len("javafx-"):-len(suffix)]
        if module not in JAVAFX_MODULES:
            raise ValueError(f"Unexpected JavaFX module in inventory: {name}")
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
) -> dict:
    root_ref = archive.name
    root_directory = f"jGnash-{version}-{target['id']}"
    non_javafx, target_javafx = target_jars(jars, target["classifier"])
    expected_jars = non_javafx | target_javafx

    launcher_component, cargo_components, cargo_dependencies = cargo_runtime(cargo)
    components: list[dict] = list(cargo_components) if target["windows"] else []
    dependencies: list[dict] = list(cargo_dependencies) if target["windows"] else []

    paths: set[PurePosixPath] = set()
    relative_paths: set[str] = set()
    bundled_refs: list[str] = []
    seen_jars: set[str] = set()
    entry_modes: dict[str, int] = {}
    script_texts: dict[str, str] = {}
    with ZipFile(archive) as bundle:
        for entry in bundle.infolist():
            if entry.is_dir():
                continue
            path = PurePosixPath(entry.filename)
            if path.parts[0] != root_directory or path in paths or ".." in path.parts:
                raise ValueError(f"Unexpected or duplicate ZIP entry: {entry.filename}")
            relative = PurePosixPath(*path.parts[1:])
            relative_text = relative.as_posix()
            if "bootloader" in relative_text.lower():
                raise ValueError(f"Unexpected bootloader content in ZIP: {path}")
            if relative_text in relative_paths:
                raise ValueError(f"Duplicate relative ZIP entry: {relative_text}")
            paths.add(path)
            relative_paths.add(relative_text)
            entry_modes[relative_text] = (entry.external_attr >> 16) & 0o777
            with bundle.open(entry) as stream:
                data = stream.read()
            if relative_text in REQUIRED_SCRIPTS:
                script_texts[relative_text] = data.decode("utf-8")
            digest = digest_bytes(data)
            component = {
                "type": "file",
                "name": relative_text,
                "bom-ref": entry.filename,
            }
            if relative.suffix == ".jar":
                item = jars.get(relative.name)
                if item is None or sha256(Path(item["file"])) != digest:
                    raise ValueError(f"ZIP JAR does not match a resolved Gradle artifact: {relative}")
                component.update(
                    type="library", group=item["group"], name=item["name"], version=item["version"],
                    purl=purl("maven", item["name"], item["version"], item["group"]),
                )
                if relative.name in seen_jars:
                    raise ValueError(f"Duplicate JAR basename in ZIP: {relative.name}")
                seen_jars.add(relative.name)
                if relative.name == f"jgnash-fx-{version}.jar":
                    verify_app_jar_has_no_downloader(data, relative.name)
            elif relative.name == "jGnash.exe":
                if not target["windows"]:
                    raise ValueError(f"Windows launcher found in {target['id']} ZIP: {relative}")
                if sha256(launcher) != digest:
                    raise ValueError("ZIP launcher does not match the Cargo build output")
                component.update(launcher_component, type="application", name="jGnash.exe")
            elif relative.suffix.lower() in NATIVE_SUFFIXES:
                raise ValueError(f"Unrecognized native component in ZIP: {relative}")
            component["hashes"] = [{"alg": "SHA-256", "content": digest}]
            components.append(component)
            bundled_refs.append(component["bom-ref"])

    if seen_jars != expected_jars:
        missing = sorted(expected_jars - seen_jars)
        extra = sorted(seen_jars - expected_jars)
        raise ValueError(f"{target['id']} ZIP JAR set mismatch; missing={missing} extra={extra}")
    if len(seen_jars) != len(non_javafx) + len(target_javafx):
        raise ValueError(f"{target['id']} ZIP contains duplicate JAR entries")

    for document in REQUIRED_ROOT_DOCUMENTS:
        if document not in relative_paths:
            raise ValueError(f"{target['id']} ZIP is missing required document {document}")
    for script in REQUIRED_SCRIPTS:
        if script not in relative_paths:
            raise ValueError(f"{target['id']} ZIP is missing required start script {script}")
    if f"plugins/mt940-{version}.jar" not in relative_paths:
        raise ValueError(f"{target['id']} ZIP is missing the shipped mt940 plugin")
    if target["windows"]:
        if "jGnash.exe" not in relative_paths:
            raise ValueError("Windows ZIP is missing jGnash.exe")
        if "jGnash" in relative_paths:
            raise ValueError("Windows ZIP must not contain the Unix launcher script")
    else:
        if "jGnash" not in relative_paths:
            raise ValueError(f"{target['id']} ZIP is missing the Unix launcher script")
        if "jGnash.exe" in relative_paths:
            raise ValueError(f"{target['id']} ZIP must not contain the Windows launcher")
        if not entry_modes["jGnash"] & 0o111 or not entry_modes["bin/jgnash"] & 0o111:
            raise ValueError(f"{target['id']} ZIP launcher scripts are not executable")

    lib_jar_names = {
        PurePosixPath(relative).name
        for relative in relative_paths
        if relative.startswith("lib/") and relative.endswith(".jar")
    }
    verify_start_script_text(
        "bin/jgnash", script_texts["bin/jgnash"], lib_jar_names, r"^CLASSPATH=(.+)$", ":"
    )
    verify_start_script_text(
        "bin/jgnash.bat", script_texts["bin/jgnash.bat"], lib_jar_names,
        r"^set CLASSPATH=(.+)$", ";", allow_wildcard=True
    )

    if not seen_jars:
        raise ValueError("Expected JVM libraries in the ZIP")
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
        bom = inventory_zip(archive, target, version, jars, cargo, launcher)
        digest = bom["metadata"]["component"]["hashes"][0]["content"]
        archive.with_suffix(".zip.sha256").write_text(
            f"{digest}  {archive.name}\n", encoding="ascii", newline="\n"
        )
        archive.with_suffix(".cdx.json").write_text(
            json.dumps(bom, indent=2) + "\n", encoding="utf-8"
        )
        print(f"Verified {len(bom['components'])} SBOM components against {archive.name}")


if __name__ == "__main__":
    main()
