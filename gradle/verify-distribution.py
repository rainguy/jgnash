#!/usr/bin/env python3
"""Verify a per-platform jGnash distribution ZIP for offline startup."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path, PurePosixPath

sys.path.insert(0, str(Path(__file__).resolve().parent))
from archive_paths import (
    ArchivePathError,
    ArchivePathTracker,
    raw_entry_is_dir,
    raw_entry_name,
    safe_extraction_target,
)
from first_run_probe import (
    FIRST_RUN_PROBE_CLASS,
    FIRST_RUN_PROBE_JAR,
    FIRST_RUN_PROBE_SOURCE,
    parse_first_run_smoke,
    write_preference_sentinel,
)

JAVAFX_MODULES = ("base", "controls", "fxml", "graphics", "media", "swing", "web")
FOREIGN_CLASSIFIERS = ("linux", "win", "mac", "mac-aarch64", "linux-aarch64", "win-x86")
REQUIRED_DOCUMENTS = ("Manual.pdf", "changelog.adoc", "README.adoc", "README.html")
REQUIRED_SCRIPTS = ("bin/jgnash", "bin/jgnash.bat")
PROBE_CLASS = "NativeImageProbe"
PROBE_SOURCE = """import java.lang.reflect.Method;
import java.security.Permission;
import java.util.List;
import java.util.function.Predicate;

public class NativeImageProbe {
    private static void requireAbsent(String className) throws Exception {
        try {
            Class.forName(className);
            throw new IllegalStateException("Runtime downloader class is still present: " + className);
        } catch (ClassNotFoundException expected) {
        }
    }

    public static void main(String[] args) throws Exception {
        System.setSecurityManager(new SecurityManager() {
            @Override
            public void checkPermission(Permission permission) {
            }

            @Override
            public void checkPermission(Permission permission, Object context) {
            }

            @Override
            public void checkConnect(String host, int port) {
                throw new SecurityException("Offline probe denied network connection: " + host + ":" + port);
            }

            @Override
            public void checkConnect(String host, int port, Object context) {
                throw new SecurityException("Offline probe denied network connection: " + host + ":" + port);
            }

            @Override
            public void checkListen(int port) {
                throw new SecurityException("Offline probe denied network listen on port " + port);
            }
        });
        System.out.println("PROBE_JAVA_VERSION=" + Runtime.version().feature());
        System.out.println("PROBE_USER_HOME=" + System.getProperty("user.home"));
        System.out.println("PROBE_JAVAFX_CACHEDIR=" + System.getProperty("javafx.cachedir", ""));
        if (Runtime.version().feature() != 21) {
            throw new IllegalStateException("Expected Java 21 runtime, found " + Runtime.version());
        }
        Class.forName("jgnash.app.jGnash");
        Class.forName("jgnash.app.jGnashFx");
        requireAbsent("jgnash.bootloader.BootLoader");
        requireAbsent("jgnash.bootloader.BootLoaderDialog");
        Class.forName("jgnash.engine.EngineFactory");
        Class.forName("javafx.application.Application");
        Class.forName("javafx.scene.Scene");
        Class.forName("javafx.fxml.FXMLLoader");
        System.loadLibrary("awt");
        Class<?> nativeLoader = Class.forName("com.sun.glass.utils.NativeLibLoader");
        Method loadLibrary = nativeLoader.getMethod("loadLibrary", String.class);
        loadLibrary.invoke(null, "glass");
        Class<?> pluginFactory = Class.forName("jgnash.plugin.PluginFactory");
        Method loadPlugins = pluginFactory.getMethod("loadPlugins", Predicate.class);
        loadPlugins.invoke(null, (Predicate<Object>) plugin -> true);
        List<?> plugins = (List<?>) pluginFactory.getMethod("getPlugins").invoke(null);
        if (plugins.isEmpty()) {
            throw new IllegalStateException("No plugins loaded from the packaged distribution");
        }
        for (Object plugin : plugins) {
            System.out.println("PROBE_PLUGIN=" + plugin.getClass().getName());
        }
        System.out.println("NATIVE_IMAGE_PROBE: PASS");
    }
}
"""


class VerificationError(Exception):
    """Raised when a distribution ZIP fails verification."""


def fail(message: str) -> None:
    raise VerificationError(message)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run(command: list[str], env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        command,
        env=env,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=180,
    )


def jvm_property(name: str, value: Path | str) -> str:
    text = str(value)
    if '"' in text:
        fail(f"path contains an unsupported quote character: {text}")
    if any(character.isspace() for character in text):
        return f'-D{name}="{text}"'
    return f"-D{name}={text}"


def agent_tool_options(probe_jar: Path, monocle: Path) -> list[str]:
    text = str(probe_jar)
    if '"' in text:
        fail(f"path contains an unsupported quote character: {text}")
    if any(character.isspace() for character in text):
        agent_option = f'-javaagent:"{text}"'
    else:
        agent_option = f"-javaagent:{text}"
    return [agent_option, jvm_property("firstRunProbe.monocle", monocle)]


def isolated_environment(home: Path, java_home: Path | None = None) -> dict[str, str]:
    home = home.resolve()
    home.mkdir(parents=True, exist_ok=True)
    cache = home / "javafx-cache"
    temporary = home / "tmp"
    cache.mkdir(parents=True, exist_ok=True)
    temporary.mkdir(parents=True, exist_ok=True)
    (home / ".cache").mkdir(parents=True, exist_ok=True)
    (home / ".config").mkdir(parents=True, exist_ok=True)
    environment = os.environ.copy()
    environment["HOME"] = str(home)
    environment["USERPROFILE"] = str(home)
    environment["XDG_CACHE_HOME"] = str(home / ".cache")
    environment["XDG_CONFIG_HOME"] = str(home / ".config")
    environment["TMPDIR"] = str(temporary)
    environment["TEMP"] = str(temporary)
    environment["TMP"] = str(temporary)
    environment.pop("_JAVA_OPTIONS", None)
    environment.pop("JDK_JAVA_OPTIONS", None)
    environment["JAVA_TOOL_OPTIONS"] = " ".join([
        jvm_property("user.home", home),
        jvm_property("javafx.cachedir", cache),
        jvm_property("java.io.tmpdir", temporary),
        jvm_property(
            "java.util.prefs.PreferencesFactory",
            "jgnash.util.prefs.MapPreferencesFactory",
        ),
        "-Djava.awt.headless=true",
        "-Djava.security.manager=allow",
    ])
    if java_home is not None:
        environment["JAVA_HOME"] = str(java_home.resolve())
        binary = java_home.resolve() / "bin"
        environment["PATH"] = str(binary) + os.pathsep + environment.get("PATH", "")
    return environment


def same_path(actual: str, expected: Path) -> bool:
    if not actual:
        return False
    try:
        actual_path = os.path.normcase(str(Path(actual).resolve()))
        expected_path = os.path.normcase(str(expected.resolve()))
    except OSError:
        return False
    return actual_path == expected_path


def extract_archive(archive: Path, destination: Path) -> Path:
    tracker = ArchivePathTracker()
    entries: list[tuple[zipfile.ZipInfo, Path]] = []
    with zipfile.ZipFile(archive) as bundle:
        for info in bundle.infolist():
            name = raw_entry_name(info)
            is_dir = raw_entry_is_dir(info)
            try:
                parts = tracker.add(name, directory=is_dir)
            except ArchivePathError as error:
                fail(str(error))
            if is_dir:
                continue
            try:
                target = safe_extraction_target(destination, parts)
            except ArchivePathError as error:
                fail(str(error))
            entries.append((info, target))
        for info, target in entries:
            target.parent.mkdir(parents=True, exist_ok=True)
            if target.is_symlink():
                fail(f"refusing to write through a symlink: {target}")
            with bundle.open(info) as stream, target.open("wb") as output:
                output.write(stream.read())
            mode = (info.external_attr >> 16) & 0o777
            if mode & 0o111:
                target.chmod(target.stat().st_mode | 0o111)
    return destination


def plugin_activator(plugin_jar: Path) -> str:
    with zipfile.ZipFile(plugin_jar) as archive:
        try:
            manifest = archive.read("META-INF/MANIFEST.MF").decode("utf-8")
        except KeyError:
            fail(f"plugin {plugin_jar.name} is missing META-INF/MANIFEST.MF")
    for line in manifest.splitlines():
        if line.startswith("Plugin-Activator:"):
            return line.split(":", 1)[1].strip()
    fail(f"plugin {plugin_jar.name} is missing Plugin-Activator")
    return ""


def expected_lib_jars(args: argparse.Namespace) -> set[str]:
    cached = getattr(args, "_expected_lib_jars", None)
    if cached is not None:
        return set(cached)
    path_value = getattr(args, "expected_jars_file", None)
    if path_value is None:
        fail("distribution verification requires the expected runtime JAR list")
    path = Path(path_value)
    if not path.is_file():
        fail(f"expected runtime JAR list does not exist: {path}")
    names: list[str] = []
    seen: set[str] = set()
    for raw in path.read_text(encoding="utf-8").splitlines():
        name = raw.strip()
        if not name:
            continue
        if "/" in name or "\\" in name or ":" in name or name in (".", ".."):
            fail(f"expected runtime JAR list contains an invalid entry: {name!r}")
        if not name.endswith(".jar"):
            fail(f"expected runtime JAR is not a .jar file: {name!r}")
        folded = name.casefold()
        if folded in seen:
            fail(f"expected runtime JAR list contains a duplicate entry: {name!r}")
        seen.add(folded)
        names.append(name)
    if not names:
        fail("expected runtime JAR list is empty")
    args._expected_lib_jars = sorted(names)
    return set(names)


def verify_start_script(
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
        fail(f"start script has no classpath definition: {name}")
    raw = match.group(1).strip()
    normalized = raw.replace("\\", "/").replace("%APP_HOME%", "$APP_HOME")
    if allow_wildcard and normalized.strip('"') == "$APP_HOME/lib/*":
        return
    entries = [part.strip() for part in raw.split(separator) if part.strip()]
    expected = {f"$APP_HOME/lib/{jar}" for jar in expected_lib_jars}
    actual = {entry.replace("\\", "/").replace("%APP_HOME%", "$APP_HOME") for entry in entries}
    if actual != expected:
        fail(f"start script {name} classpath mismatch: missing={sorted(expected - actual)} "
             f"extra={sorted(actual - expected)}")


def verify_layout(root: Path, args: argparse.Namespace) -> dict:
    expected_lib = expected_lib_jars(args)
    expected_fx = {
        f"javafx-{module}-{args.javafx_version}-{args.fx_classifier}.jar"
        for module in JAVAFX_MODULES
    }
    for name in expected_lib:
        if name.startswith("javafx-") and name not in expected_fx:
            fail(f"unexpected JavaFX runtime jar in expected inventory: {name}")
    missing_fx = sorted(expected_fx - expected_lib)
    if missing_fx:
        fail(f"expected runtime inventory is missing host JavaFX jars: {missing_fx}")
    app_jar_name = f"jgnash-fx-{args.version}.jar"
    if app_jar_name not in expected_lib:
        fail(f"expected runtime inventory is missing application jar {app_jar_name}")
    plugin_rel = f"plugins/mt940-{args.version}.jar"
    expected_jar_paths = {f"lib/{name}" for name in expected_lib} | {plugin_rel}

    files: dict[str, Path] = {}
    for path in sorted(root.rglob("*")):
        if path.is_symlink():
            fail(f"distribution contains a symbolic link: {path.relative_to(root).as_posix()}")
        if path.is_file():
            files[path.relative_to(root).as_posix()] = path
    if not (root / "lib").is_dir():
        fail(f"missing lib directory in {root}")
    for relative in files:
        folded = relative.casefold()
        if folded.endswith(".jar") and relative not in expected_jar_paths:
            fail(f"unexpected JAR path in distribution: {relative}")
        if relative.startswith("lib/") and relative not in expected_jar_paths:
            fail(f"unexpected entry in lib directory: {relative}")
        if relative.startswith("plugins/") and relative != plugin_rel:
            fail(f"unexpected entry in plugins directory: {relative}")
    missing_files = sorted(expected_jar_paths - set(files))
    if missing_files:
        fail(f"missing distribution JAR paths: {missing_files}")
    for name in sorted(expected_lib):
        if name.startswith("javafx-") and name not in expected_fx:
            fail(f"unexpected JavaFX jar in distribution: {name}")
        for classifier in FOREIGN_CLASSIFIERS:
            if classifier != args.fx_classifier and name.endswith(f"-{classifier}.jar"):
                fail(f"foreign JavaFX classifier {classifier} in distribution: {name}")

    jars = expected_lib
    app_jar = root / "lib" / app_jar_name
    with zipfile.ZipFile(app_jar) as archive:
        for entry in archive.namelist():
            if entry.startswith("jgnash/bootloader/") or entry.endswith("bootloader.properties"):
                fail(f"runtime JavaFX downloader content remains in {app_jar.name}: {entry}")

    for document in REQUIRED_DOCUMENTS:
        path = root / document
        if not path.is_file() or path.stat().st_size == 0:
            fail(f"missing or empty document {document}")
    for script in REQUIRED_SCRIPTS:
        path = root / script
        if not path.is_file():
            fail(f"missing start script {script}")
    for script in ("bin/jgnash", "bin/jgnash.bat"):
        text = (root / script).read_text(encoding="utf-8")
        if script == "bin/jgnash":
            verify_start_script(script, text, jars, r"^CLASSPATH=(.+)$", ":")
        else:
            verify_start_script(
                script, text, jars, r"^set CLASSPATH=(.+)$", ";", allow_wildcard=True
            )

    plugin_jar = root / plugin_rel
    if not plugin_jar.is_file():
        fail(f"missing shipped plugin {plugin_jar.name}")
    activator = plugin_activator(plugin_jar)

    if args.target.startswith("windows"):
        if not (root / "jGnash.exe").is_file():
            fail("Windows distribution is missing jGnash.exe")
        if (root / "jGnash").exists():
            fail("Windows distribution must not contain the Unix launcher")
    else:
        launcher = root / "jGnash"
        if not launcher.is_file():
            fail("Unix distribution is missing the jGnash launcher")
        if not os.access(launcher, os.X_OK) or not os.access(root / "bin/jgnash", os.X_OK):
            fail("Unix launcher scripts are not executable")
        for script in ("jGnash", "bin/jgnash"):
            data = (root / script).read_bytes()
            if b"\r" in data:
                fail(
                    f"Unix entry point {script} contains CR characters; "
                    "LF line endings are required"
                )
            if not data.startswith(b"#!"):
                fail(f"Unix entry point {script} is missing a shebang")
        if (root / "jGnash.exe").exists():
            fail("Unix distribution must not contain the Windows launcher")

    return {
        "libJars": len(jars),
        "javafxJars": sorted(name for name in jars if name.startswith("javafx-")),
        "pluginActivator": activator,
    }


def verify_windows_launcher_identity(root: Path, args: argparse.Namespace) -> str | None:
    if not args.target.startswith("windows"):
        return None
    source_value = getattr(args, "launcher_source", None)
    if source_value is None:
        fail("Windows distribution verification requires --launcher-source")
    source = Path(source_value)
    if not source.is_file():
        fail(f"fresh Windows launcher source does not exist: {source}")
    packaged = root / "jGnash.exe"
    if not packaged.is_file():
        fail("Windows distribution is missing jGnash.exe")
    if sha256(source) != sha256(packaged):
        fail("packaged Windows launcher does not match the freshly built Rust launcher")
    return sha256(packaged)


def verify_offline_probe(root: Path, args: argparse.Namespace, expected_plugin: str) -> str:
    java_home = Path(args.java_home)
    javac = java_home / "bin" / ("javac.exe" if args.target.startswith("windows") else "javac")
    java = java_home / "bin" / ("java.exe" if args.target.startswith("windows") else "java")
    if not javac.is_file() or not java.is_file():
        fail(f"Java 21 toolchain is unavailable under {java_home}")

    with tempfile.TemporaryDirectory(prefix="jgnash-distribution-probe-") as directory:
        workspace = Path(directory)
        probe_home = workspace / "home"
        environment = isolated_environment(probe_home)
        source = workspace / f"{PROBE_CLASS}.java"
        source.write_text(PROBE_SOURCE, encoding="utf-8")
        classes = workspace / "classes"
        classes.mkdir()
        compile_result = run([str(javac), "-d", str(classes), str(source)])
        if compile_result.returncode != 0:
            fail(f"offline probe failed to compile:\n{compile_result.stdout}\n{compile_result.stderr}")
        library_path = str(root / "lib" / "*")
        classpath = str(classes) + os.pathsep + library_path
        result = run([str(java), "-cp", classpath, PROBE_CLASS], env=environment)
        if result.returncode != 0:
            fail(
                f"offline probe failed with exit code {result.returncode}:\n"
                f"{result.stdout}\n{result.stderr}"
            )
        if "NATIVE_IMAGE_PROBE: PASS" not in result.stdout:
            fail(f"offline probe produced unexpected output:\n{result.stdout}\n{result.stderr}")

        values: dict[str, str] = {}
        plugins: list[str] = []
        for raw in result.stdout.splitlines():
            line = raw.strip()
            if line.startswith("PROBE_PLUGIN="):
                plugins.append(line.split("=", 1)[1].strip())
            elif line.startswith("PROBE_") and "=" in line:
                key, value = line.split("=", 1)
                values[key] = value.strip()
        if values.get("PROBE_JAVA_VERSION") != "21":
            fail(f"offline probe did not run on Java 21: {result.stdout}")
        if not same_path(values.get("PROBE_USER_HOME", ""), probe_home):
            fail(f"offline probe did not isolate user.home: {values.get('PROBE_USER_HOME')!r}")
        if not same_path(values.get("PROBE_JAVAFX_CACHEDIR", ""), probe_home / "javafx-cache"):
            fail(
                f"offline probe did not isolate javafx.cachedir: "
                f"{values.get('PROBE_JAVAFX_CACHEDIR')!r}"
            )
        cache_files = [
            path.name for path in (probe_home / "javafx-cache").rglob("*") if path.is_file()
        ]
        if not any(name in {"libglass.so", "glass.dll", "libglass.dylib"} for name in cache_files):
            fail(f"offline probe did not extract the JavaFX native library into the cache: {cache_files}")
        if plugins != [expected_plugin]:
            fail(f"offline probe loaded plugins {plugins}, expected {[expected_plugin]}")
    return "offline probe loaded jGnash, JavaFX, Glass, and the bundled plugin with network access denied"


def verify_first_run(root: Path, args: argparse.Namespace, expected_plugin: str) -> str:
    java_home = Path(args.java_home)
    javac = java_home / "bin" / ("javac.exe" if args.target.startswith("windows") else "javac")
    if not javac.is_file():
        fail(f"Java 21 compiler is unavailable under {java_home}")
    monocle_value = getattr(args, "monocle_jar", None)
    if monocle_value is None:
        fail("first-run smoke requires --monocle-jar")
    monocle = Path(monocle_value)
    if not monocle.is_file():
        fail(f"Monocle headless JavaFX jar does not exist: {monocle}")

    with tempfile.TemporaryDirectory(prefix="jgnash-distribution-first-run-") as directory:
        workspace = Path(directory)
        probe_home = workspace / "home"
        environment = isolated_environment(probe_home, java_home)
        sentinel_path, sentinel_bytes = write_preference_sentinel(probe_home)
        source = workspace / f"{FIRST_RUN_PROBE_CLASS}.java"
        source.write_text(FIRST_RUN_PROBE_SOURCE, encoding="utf-8")
        classes = workspace / "classes"
        classes.mkdir()
        compile_result = run([str(javac), "-d", str(classes), str(source)])
        if compile_result.returncode != 0:
            fail(
                f"first-run probe failed to compile:\n"
                f"{compile_result.stdout}\n{compile_result.stderr}"
            )
        probe_jar = workspace / FIRST_RUN_PROBE_JAR
        with zipfile.ZipFile(probe_jar, "w", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr(
                "META-INF/MANIFEST.MF",
                f"Manifest-Version: 1.0\nPremain-Class: {FIRST_RUN_PROBE_CLASS}\n\n",
            )
            for class_file in sorted(classes.rglob("*.class")):
                archive.write(class_file, class_file.relative_to(classes).as_posix())
        environment["JAVA_TOOL_OPTIONS"] = " ".join(
            [environment["JAVA_TOOL_OPTIONS"], *agent_tool_options(probe_jar, monocle)]
        )
        if args.target.startswith("windows"):
            if os.name != "nt":
                fail("Windows first-run smoke requires a Windows host")
            launcher = [str(root / "jGnash.exe")]
        else:
            launcher = [str(root / "jGnash")]
        result = run(launcher, env=environment)
        if result.returncode != 0:
            fail(
                f"offline first-run smoke failed with exit code {result.returncode}:\n"
                f"{result.stdout}\n{result.stderr}"
            )
        try:
            detail = parse_first_run_smoke(result.stdout)
        except ValueError as error:
            fail(f"{error}:\n{result.stdout}\n{result.stderr}")
        if not detail.startswith("PASS"):
            fail(f"offline first-run smoke did not report PASS: {detail}")
        fields = dict(
            item.split("=", 1) for item in detail.split() if "=" in item
        )
        for required in ("stageShowing", "scene", "menuBar", "tabViewPane", "statusBar"):
            if fields.get(required) != "true":
                fail(f"offline first-run smoke did not confirm {required}: {detail}")
        if fields.get("prefsIsolated") != "true":
            fail(f"offline first-run smoke did not isolate preferences: {detail}")
        if fields.get("prefsSentinel") != "none":
            fail(f"offline first-run smoke read host preference sentinel: {detail}")
        if not sentinel_path.is_file() or sentinel_path.read_bytes() != sentinel_bytes:
            fail("offline first-run smoke modified the host preference sentinel")
        plugins = [entry for entry in fields.get("plugins", "").split(",") if entry]
        if plugins != [expected_plugin]:
            fail(
                f"offline first-run smoke loaded plugins {plugins}, "
                f"expected {[expected_plugin]}"
            )
        cache_files = [
            path.name for path in (probe_home / "javafx-cache").rglob("*") if path.is_file()
        ]
        if not cache_files:
            fail("offline first-run smoke did not populate the isolated JavaFX cache")
        network = fields.get("networkDenied", "unknown")
    return (
        f"offline first-run smoke showed the application window with plugin "
        f"{expected_plugin} (networkDenied={network})"
    )


def verify_launchers(root: Path, args: argparse.Namespace) -> str:
    java_home = Path(args.java_home)
    with tempfile.TemporaryDirectory(prefix="jgnash-distribution-launcher-") as directory:
        environment = isolated_environment(Path(directory), java_home)
        if args.target.startswith("windows"):
            if os.name != "nt":
                return "Windows launcher execution skipped on non-Windows host"
            checks = [
                ("jGnash.exe --version", [str(root / "jGnash.exe"), "--version"], "version"),
                ("jGnash.exe --help", [str(root / "jGnash.exe"), "--help"], "help"),
                ("bin/jgnash.bat --version",
                 ["cmd.exe", "/c", str(root / "bin" / "jgnash.bat"), "--version"], "version"),
                ("bin/jgnash.bat --help",
                 ["cmd.exe", "/c", str(root / "bin" / "jgnash.bat"), "--help"], "help"),
            ]
        else:
            checks = [
                ("jGnash --version", [str(root / "jGnash"), "--version"], "version"),
                ("jGnash --help", [str(root / "jGnash"), "--help"], "help"),
            ]
        expected_version = f"jGnash {args.version}"
        for label, command, kind in checks:
            result = run(command, env=environment)
            if result.returncode != 0:
                fail(
                    f"distribution launcher {label} failed with exit code {result.returncode}:\n"
                    f"{result.stdout}\n{result.stderr}"
                )
            if kind == "version":
                if expected_version not in result.stdout:
                    fail(
                        f"distribution launcher {label} did not report '{expected_version}': "
                        f"{result.stdout}"
                    )
            else:
                if not result.stdout.strip():
                    fail(
                        f"distribution launcher {label} produced no help output:\n"
                        f"{result.stdout}\n{result.stderr}"
                    )
                if "--bypassBootloader" in result.stdout:
                    fail(
                        f"distribution launcher {label} still advertises the removed "
                        "--bypassBootloader option"
                    )
    if args.target.startswith("windows"):
        return f"jGnash.exe and bin/jgnash.bat reported '{expected_version}' and accepted --help"
    return f"distribution launcher reported '{expected_version}' and accepted --help"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", required=True, type=Path)
    parser.add_argument("--target", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--javafx-version", required=True)
    parser.add_argument("--fx-classifier", required=True)
    parser.add_argument("--java-home", required=True)
    parser.add_argument("--report", required=True, type=Path)
    parser.add_argument("--expected-jars-file", required=True, type=Path)
    parser.add_argument("--monocle-jar", required=True, type=Path)
    parser.add_argument("--launcher-source", type=Path)
    args = parser.parse_args()

    archive = args.archive.resolve()
    if not archive.is_file():
        fail(f"distribution ZIP does not exist: {archive}")
    root_name = f"jGnash-{args.version}-{args.target}"
    with tempfile.TemporaryDirectory(prefix="jgnash-distribution-") as directory:
        root = extract_archive(archive, Path(directory) / "extracted") / root_name
        if not root.is_dir():
            fail(f"distribution ZIP is missing the expected top-level directory {root_name}")
        extra = sorted(path.name for path in root.parent.iterdir() if path.name != root_name)
        if extra:
            fail(f"distribution ZIP has unexpected top-level entries: {extra}")

        layout = verify_layout(root, args)
        launcher_identity = verify_windows_launcher_identity(root, args)
        offline_probe = verify_offline_probe(root, args, layout["pluginActivator"])
        first_run = verify_first_run(root, args, layout["pluginActivator"])
        launcher = verify_launchers(root, args)

    report = {
        "target": args.target,
        "version": args.version,
        "javafxVersion": args.javafx_version,
        "archive": str(archive),
        "archiveSha256": sha256(archive),
        "launcherSha256": launcher_identity,
        "layout": layout,
        "checks": {
            "offlineProbe": offline_probe,
            "firstRunSmoke": first_run,
            "launcherSmoke": launcher,
        },
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(
        f"Verified {args.target} distribution ZIP: {layout['libJars']} lib jars, "
        f"{offline_probe}; {first_run}; {launcher}."
    )


if __name__ == "__main__":
    try:
        main()
    except VerificationError as error:
        raise SystemExit(f"Distribution verification failed: {error}")
    except subprocess.TimeoutExpired as exception:
        raise SystemExit(f"Distribution verification failed: timed out running {exception.cmd}")
