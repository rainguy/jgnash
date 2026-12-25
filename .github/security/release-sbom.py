"""Write a CycloneDX inventory for the exact legacy distribution ZIP."""

import hashlib
import json
import sys
from pathlib import Path, PurePosixPath
from urllib.parse import quote
from zipfile import ZipFile


def read_json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def sha256(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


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


def inventory_zip(archive: Path, gradle: dict, cargo: dict, launcher: Path) -> dict:
    version = gradle["version"]
    root_ref = f"jgnash-{version}-bin.zip"
    launcher_component, components, dependencies = cargo_runtime(cargo)
    jars = {}
    for item in gradle["jars"]:
        filename = Path(item["file"]).name
        if filename in jars and jars[filename] != item:
            raise ValueError(f"Ambiguous Gradle artifact name: {filename}")
        jars[filename] = item

    paths = set()
    bundled_refs = []
    packaged_jars = 0
    with ZipFile(archive) as bundle:
        for entry in bundle.infolist():
            if entry.is_dir():
                continue
            path = PurePosixPath(entry.filename)
            if path.parts[0] != f"jGnash-{version}" or path in paths or ".." in path.parts:
                raise ValueError(f"Unexpected or duplicate ZIP entry: {entry.filename}")
            paths.add(path)
            with bundle.open(entry) as stream:
                digest = hashlib.file_digest(stream, "sha256").hexdigest()
            component = {"type": "file", "name": str(path.relative_to(path.parts[0])),
                         "bom-ref": entry.filename}
            if path.suffix == ".jar":
                item = jars.get(path.name)
                if item is None or sha256(Path(item["file"])) != digest:
                    raise ValueError(f"ZIP JAR does not match a resolved Gradle artifact: {path}")
                component.update(
                    type="library", group=item["group"], name=item["name"], version=item["version"],
                    purl=purl("maven", item["name"], item["version"], item["group"]),
                )
                packaged_jars += 1
            elif path.name == "jGnash.exe":
                if sha256(launcher) != digest:
                    raise ValueError("ZIP launcher does not match the Cargo build output")
                component.update(launcher_component, type="application", name="jGnash.exe")
            elif path.suffix.lower() in {".exe", ".dll", ".so", ".dylib"}:
                raise ValueError(f"Unrecognized native component in ZIP: {path}")
            component["hashes"] = [{"alg": "SHA-256", "content": digest}]
            components.append(component)
            bundled_refs.append(component["bom-ref"])

    if not packaged_jars or PurePosixPath(f"jGnash-{version}/jGnash.exe") not in paths:
        raise ValueError("Expected JVM libraries and a Windows launcher in the ZIP")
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
    archive = output / f"jgnash-{gradle['version']}-bin.zip"
    bom = inventory_zip(archive, gradle, read_json(cargo_metadata), launcher)
    digest = bom["metadata"]["component"]["hashes"][0]["content"]
    archive.with_suffix(".zip.sha256").write_text(f"{digest}  {archive.name}\n", encoding="ascii", newline="\n")
    archive.with_suffix(".cdx.json").write_text(json.dumps(bom, indent=2) + "\n", encoding="utf-8")
    print(f"Verified {len(bom['components'])} SBOM components against {archive.name}")


if __name__ == "__main__":
    main()
