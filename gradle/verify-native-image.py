#!/usr/bin/env python3
"""Verify an unsigned jpackage application image for one supported target."""

import argparse
import hashlib
import json
import os
import pathlib
import subprocess
import tempfile
import zipfile
from pathlib import Path

DOCS = ("COPYING", "README.adoc", "README.html", "changelog.adoc", "Manual.pdf")
JAVAFX_MODULES = ("base", "controls", "fxml", "graphics", "media", "swing", "web")
REQUIRED_MODULES = {
    "java.base", "java.desktop", "java.logging", "java.management", "java.naming",
    "java.prefs", "java.scripting", "java.sql", "java.transaction.xa", "java.xml",
    "jdk.unsupported",
}
FOREIGN_CLASSIFIERS = ("linux", "win", "mac", "mac-aarch64", "linux-aarch64", "win-x86")


def fail(message: str) -> None:
    raise SystemExit(f"Native image verification failed: {message}")


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def directory_size(path: Path) -> int:
    return sum(item.stat().st_size for item in path.rglob("*") if item.is_file())


def run(command: list[str], env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        command,
        env=env,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=120,
    )


def verify_structure(args: argparse.Namespace, image: Path) -> dict:
    launcher = image / args.launcher
    if not launcher.is_file():
        fail(f"missing launcher {launcher}")

    runtime = image / args.runtime_dir
    release = runtime / "release"
    if not release.is_file():
        fail(f"missing runtime release file {release}")
    release_text = release.read_text(encoding="utf-8")
    if 'JAVA_VERSION="21.' not in release_text:
        fail(f"runtime does not declare a Java 21 version in {release}")
    modules_line = next(
        (line for line in release_text.splitlines() if line.startswith("MODULES=")),
        None,
    )
    if modules_line is None:
        fail(f"runtime release file does not declare modules: {release}")
    modules = set(modules_line.removeprefix("MODULES=").strip('"').split())
    missing_modules = sorted(REQUIRED_MODULES - modules)
    if missing_modules:
        fail(f"bundled runtime is missing required modules: {missing_modules}")

    app_directory = image / args.app_jars
    if not app_directory.is_dir():
        fail(f"missing application jar directory {app_directory}")
    app_jars = {jar.name: jar for jar in app_directory.glob("*.jar")}
    main_jar = app_jars.get(f"jgnash-fx-{args.version}.jar")
    if main_jar is None:
        fail(f"missing main jar jgnash-fx-{args.version}.jar in {app_directory}")
    for module in ("core", "convert", "plugin", "report-core", "resources", "bayes"):
        jar_name = f"jgnash-{module}-{args.version}.jar"
        if jar_name not in app_jars:
            fail(f"missing application jar {jar_name}")
    if f"mt940-{args.version}.jar" in app_jars:
        fail("the mt940 plugin must not be bundled on the application classpath")

    for module in JAVAFX_MODULES:
        expected = f"javafx-{module}-{args.javafx_version}-{args.fx_classifier}.jar"
        if expected not in app_jars:
            fail(f"missing host JavaFX jar {expected}")
    for jar_name in app_jars:
        if not jar_name.startswith("javafx-"):
            continue
        if not jar_name.endswith(f"-{args.fx_classifier}.jar"):
            fail(f"foreign JavaFX classifier in image: {jar_name}")
        for classifier in FOREIGN_CLASSIFIERS:
            if classifier != args.fx_classifier and jar_name.endswith(f"-{classifier}.jar"):
                fail(f"foreign JavaFX classifier {classifier} in image: {jar_name}")

    graphics_jar = app_jars[f"javafx-graphics-{args.javafx_version}-{args.fx_classifier}.jar"]
    with zipfile.ZipFile(graphics_jar) as archive:
        if args.glass_entry not in archive.namelist():
            fail(f"host JavaFX native library {args.glass_entry} is missing from {graphics_jar.name}")

    cfg_files = sorted(app_directory.glob("*.cfg"))
    if len(cfg_files) != 1:
        fail(f"expected one jpackage launcher configuration in {app_directory}, found {len(cfg_files)}")
    cfg_text = cfg_files[0].read_text(encoding="utf-8")
    expected_lines = (
        "app.mainclass=jgnash.app.jGnash",
        f"app.classpath=$APPDIR/jgnash-fx-{args.version}.jar",
        "arguments=--bypassBootloader",
    )
    for line in expected_lines:
        if line not in cfg_text.splitlines():
            fail(f"launcher configuration is missing '{line}'")

    plugin_jar = image / args.plugin_dir / args.plugin_jar
    if not plugin_jar.is_file():
        fail(f"missing shipped plugin {plugin_jar}")
    with zipfile.ZipFile(plugin_jar) as archive:
        manifest = archive.read("META-INF/MANIFEST.MF").decode("utf-8", errors="replace")
    if "Plugin-Version: 2.25" not in manifest or "Plugin-Activator:" not in manifest:
        fail(f"plugin manifest in {plugin_jar} is missing the expected attributes")

    docs_directory = image / args.docs_dir
    for name in DOCS:
        document = docs_directory / name
        if not document.is_file() or document.stat().st_size == 0:
            fail(f"missing bundled documentation {document}")

    return {
        "launcher": args.launcher,
        "javaVersion": next(
            line.split("=", 1)[1].strip('"')
            for line in release_text.splitlines()
            if line.startswith("JAVA_VERSION=")
        ),
        "runtimeModules": len(modules),
        "applicationJars": len(app_jars),
        "javafxJars": sorted(
            name for name in app_jars if name.startswith("javafx-")
        ),
    }


def verify_stats(args: argparse.Namespace, image: Path) -> dict[str, dict[str, int]]:
    runtime = image / args.runtime_dir
    app = image / args.app_jars
    return {
        "total": {"bytes": directory_size(image)},
        "runtime": {"bytes": directory_size(runtime)},
        "appJars": {"bytes": directory_size(app)},
    }


def verify_payload_smoke(args: argparse.Namespace, image: Path) -> str:
    java = Path(args.java_home) / "bin" / ("java.exe" if args.target.startswith("windows") else "java")
    javac = Path(args.java_home) / "bin" / ("javac.exe" if args.target.startswith("windows") else "javac")
    if not java.is_file() or not javac.is_file():
        fail(f"Java 21 toolchain is unavailable under {args.java_home}")

    source = """
import java.lang.reflect.Method;

public class NativePayloadSmoke {
    public static void main(String[] args) throws Exception {
        Class.forName("jgnash.app.jGnash");
        Class.forName("jgnash.app.jGnashFx");
        Class.forName("jgnash.engine.EngineFactory");
        Class<?> loader = Class.forName("com.sun.glass.utils.NativeLibLoader");
        Method load = loader.getMethod("loadLibrary", String.class);
        load.invoke(null, "glass");
        System.out.println("native payload smoke passed");
    }
}
"""
    with tempfile.TemporaryDirectory(prefix="jgnash-native-smoke-") as directory:
        root = Path(directory)
        (root / "NativePayloadSmoke.java").write_text(source, encoding="utf-8")
        compile_result = run([str(javac), "-d", str(root), str(root / "NativePayloadSmoke.java")])
        if compile_result.returncode != 0:
            fail(f"payload smoke failed to compile:\n{compile_result.stdout}\n{compile_result.stderr}")
        class_path = f"{root}{os.pathsep}{image / args.app_jars}{os.sep}*"
        run_result = run([str(java), "-cp", class_path, "NativePayloadSmoke"])
        if run_result.returncode != 0:
            fail(f"payload smoke failed:\n{run_result.stdout}\n{run_result.stderr}")
        if "native payload smoke passed" not in run_result.stdout:
            fail(f"payload smoke produced unexpected output: {run_result.stdout}")
        return "native payload smoke passed"


def verify_launcher(args: argparse.Namespace, image: Path) -> str:
    launcher = image / args.launcher
    with tempfile.TemporaryDirectory(prefix="jgnash-native-launcher-") as directory:
        environment = os.environ.copy()
        environment["HOME"] = directory
        environment["USERPROFILE"] = directory
        version_result = run([str(launcher), "--version"], env=environment)
        if version_result.returncode != 0:
            fail(
                f"launcher --version failed with exit code {version_result.returncode}:\n"
                f"{version_result.stdout}\n{version_result.stderr}"
            )
        expected_version = f"jGnash {args.version}"
        if expected_version not in version_result.stdout:
            fail(
                f"launcher --version did not report '{expected_version}': "
                f"{version_result.stdout}"
            )
        help_result = run([str(launcher), "--help"], env=environment)
        if help_result.returncode != 0 or "--bypassBootloader" not in help_result.stdout:
            fail(
                f"launcher --help failed with exit code {help_result.returncode}:\n"
                f"{help_result.stdout}\n{help_result.stderr}"
            )
    return f"launcher reported '{expected_version}' and accepted --help"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", required=True, type=Path)
    parser.add_argument("--target", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--javafx-version", required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--app-jars", required=True)
    parser.add_argument("--plugin-dir", required=True)
    parser.add_argument("--plugin-jar", required=True)
    parser.add_argument("--docs-dir", required=True)
    parser.add_argument("--runtime-dir", required=True)
    parser.add_argument("--fx-classifier", required=True)
    parser.add_argument("--glass-entry", required=True)
    parser.add_argument("--java-home", required=True)
    parser.add_argument("--report", required=True, type=Path)
    args = parser.parse_args()

    image = args.image.resolve()
    if not image.is_dir():
        fail(f"image directory does not exist: {image}")

    structure = verify_structure(args, image)
    sizes = verify_stats(args, image)
    payload_smoke = verify_payload_smoke(args, image)
    launcher_smoke = verify_launcher(args, image)

    jar_hashes = {
        jar.name: sha256(jar)
        for jar in sorted((image / args.app_jars).glob("*.jar"))
    }
    report = {
        "target": args.target,
        "version": args.version,
        "javafxVersion": args.javafx_version,
        "image": str(image),
        "structure": structure,
        "sizes": sizes,
        "checks": {"payloadSmoke": payload_smoke, "launcherSmoke": launcher_smoke},
        "jars": jar_hashes,
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    total_mb = sizes["total"]["bytes"] / (1024 * 1024)
    runtime_mb = sizes["runtime"]["bytes"] / (1024 * 1024)
    app_mb = sizes["appJars"]["bytes"] / (1024 * 1024)
    print(
        f"Verified {args.target} native image: total={total_mb:.1f} MiB, "
        f"runtime={runtime_mb:.1f} MiB ({structure['runtimeModules']} modules), "
        f"appJars={app_mb:.1f} MiB ({structure['applicationJars']} jars); "
        f"{payload_smoke}; {launcher_smoke}."
    )


if __name__ == "__main__":
    try:
        main()
    except subprocess.TimeoutExpired as exception:
        fail(f"timed out running {exception.cmd}")
