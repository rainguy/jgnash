#!/usr/bin/env python3
"""Build the unsigned archives twice on this target and compare their SHA-256 hashes."""

import hashlib
import subprocess
import sys
import tempfile
from pathlib import Path


ROOT = Path(__file__).resolve().parent.parent


def build_and_hash(zip_dir: Path) -> dict[str, str]:
    wrapper = "gradlew.bat" if sys.platform == "win32" else "gradlew"
    subprocess.run(
        [str(ROOT / wrapper), "clean", "jar", ":jgnash-fx:assembleDist",
         f"-Pjgnash.distDir={zip_dir}", "--no-build-cache", "--warning-mode=fail",
         "--no-daemon", "--stacktrace"],
        cwd=ROOT,
        check=True,
    )

    zips = sorted(zip_dir.glob("jgnash-*-bin.zip"))
    tars = list(ROOT.glob("jgnash-fx/build/distributions/*.tar"))
    jars = sorted(archive for archive in ROOT.glob("*/build/libs/*.jar")
                  if archive.relative_to(ROOT).parts[0] != "build-logic")
    names = {archive.name for archive in zips}
    expected_targets = ["linux-x64", "macos-aarch64"]
    if sys.platform == "win32":
        expected_targets.append("windows-x64")
    if len(zips) != len(expected_targets) or tars or not jars:
        raise SystemExit(
            f"Expected {len(expected_targets)} platform distribution ZIPs "
            f"({expected_targets}) and module JARs. "
            f"Found {len(zips)} ZIPs, {len(tars)} TARs and {len(jars)} JARs."
        )
    if not all(any(name.endswith(f"-{target}-bin.zip") for name in names)
               for target in expected_targets):
        raise SystemExit(f"Missing expected platform distribution ZIPs: {sorted(names)}")

    hashes: dict[str, str] = {
        archive.name: hashlib.sha256(archive.read_bytes()).hexdigest()
        for archive in zips
    }
    for archive in jars:
        hashes[archive.relative_to(ROOT).as_posix()] = hashlib.sha256(archive.read_bytes()).hexdigest()
    return hashes


def main() -> None:
    with tempfile.TemporaryDirectory(prefix="jgnash-reproducibility-") as directory:
        first = build_and_hash(Path(directory) / "first")
        second = build_and_hash(Path(directory) / "second")

    for name in sorted(first.keys() | second.keys()):
        if first.get(name) == second.get(name):
            print(f"{first[name]}  {name}")
        else:
            print(f"{name}: first build {first.get(name, 'missing')}, "
                  f"second build {second.get(name, 'missing')}", file=sys.stderr)
    if first != second:
        raise SystemExit("Archive hashes differ between clean builds.")
    print(f"Verified {len(first)} reproducible archives.")


if __name__ == "__main__":
    main()
