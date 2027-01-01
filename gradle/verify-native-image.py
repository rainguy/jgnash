#!/usr/bin/env python3
"""Verify an unsigned jpackage application image for one supported target."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from first_run_probe import (
    FIRST_RUN_PROBE_CLASS,
    FIRST_RUN_PROBE_JAR,
    FIRST_RUN_PROBE_SOURCE,
    parse_first_run_smoke,
    write_preference_sentinel,
)

DOCS = ("COPYING", "README.adoc", "README.html", "changelog.adoc", "Manual.pdf")
JAVAFX_MODULES = ("base", "controls", "fxml", "graphics", "media", "swing", "web")
REQUIRED_MODULES = {
    "java.base", "java.desktop", "java.logging", "java.management", "java.naming",
    "java.prefs", "java.scripting", "java.sql", "java.transaction.xa", "java.xml",
    "jdk.unsupported",
}
REQUIRED_APP_JARS = ("core", "convert", "plugin", "report-core", "resources", "bayes")
FOREIGN_CLASSIFIERS = ("linux", "win", "mac", "mac-aarch64", "linux-aarch64", "win-x86")
PLUGIN_INTERFACE_VERSION = Decimal("2.25")
EXPECTED_MAIN_CLASS = "jgnash.app.jGnash"
PROBE_CLASS = "NativeImageProbe"
PROBE_JAR = "native-image-probe.jar"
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
            // Expected after SEC-01 removal.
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
        System.out.println("PROBE_JAVA_HOME=" + System.getProperty("java.home"));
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
            throw new IllegalStateException("No plugins loaded from the packaged image");
        }
        for (Object plugin : plugins) {
            System.out.println("PROBE_PLUGIN=" + plugin.getClass().getName());
        }
        System.out.println("NATIVE_IMAGE_PROBE: PASS");
    }
}
"""


class VerificationError(Exception):
    """Raised when a packaged image fails verification."""


def fail(message: str) -> None:
    raise VerificationError(message)


@dataclass
class LauncherConfig:
    sections: dict[str, dict[str, list[str]]]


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
        timeout=180,
    )


def parse_launcher_config(text: str) -> LauncherConfig:
    sections: dict[str, dict[str, list[str]]] = {}
    current: dict[str, list[str]] | None = None
    for line_number, raw in enumerate(text.splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith(";"):
            continue
        if line.startswith("[") and line.endswith("]"):
            section_name = line[1:-1].strip()
            if not section_name:
                fail(f"launcher configuration line {line_number} has an empty section name")
            current = sections.setdefault(section_name, {})
            continue
        if current is None:
            fail(f"launcher configuration line {line_number} appears before a section header")
        if "=" not in line:
            fail(f"launcher configuration line {line_number} is missing '=': {raw}")
        key, value = line.split("=", 1)
        key = key.strip()
        if not key:
            fail(f"launcher configuration line {line_number} has an empty key")
        current.setdefault(key, []).append(value.strip())
    return LauncherConfig(sections=sections)


def resolve_launcher_classpath(config: LauncherConfig, app_directory: Path) -> list[Path]:
    application = config.sections.get("Application")
    if application is None:
        fail("launcher configuration is missing the [Application] section")
    entries = application.get("app.classpath", [])
    if not entries:
        fail("launcher configuration has no app.classpath entries")

    app_root = app_directory.resolve()
    resolved: list[Path] = []
    seen: set[str] = set()
    for raw in entries:
        normalized = raw.replace("\\", "/")
        if not normalized.startswith("$APPDIR/"):
            fail(f"unexpected launcher classpath entry (expected an $APPDIR path): {raw}")
        relative = normalized.removeprefix("$APPDIR/")
        parts = relative.split("/")
        if (not relative or relative.startswith("/")
                or any(part in ("", ".", "..") or ":" in part for part in parts)):
            fail(f"unsafe launcher classpath entry: {raw}")
        path = app_directory.joinpath(*parts)
        try:
            path.resolve().relative_to(app_root)
        except ValueError:
            fail(f"launcher classpath entry escapes the application directory: {raw}")
        if not path.is_file():
            fail(f"launcher classpath entry does not exist: {raw}")
        if path.suffix != ".jar":
            fail(f"launcher classpath entry is not a JAR file: {raw}")
        if path.name in seen:
            fail(f"duplicate launcher classpath entry: {raw}")
        seen.add(path.name)
        resolved.append(path)

    expected = {jar.name for jar in app_directory.glob("*.jar")}
    missing = sorted(expected - seen)
    if missing:
        fail("launcher configuration does not include application JARs: " + ", ".join(missing))
    return resolved


def validate_launcher_config(config: LauncherConfig, app_directory: Path, version: str) -> list[Path]:
    application = config.sections.get("Application")
    if application is None:
        fail("launcher configuration is missing the [Application] section")
    main_classes = application.get("app.mainclass", [])
    if main_classes != [EXPECTED_MAIN_CLASS]:
        fail(
            f"launcher configuration must declare app.mainclass={EXPECTED_MAIN_CLASS}, "
            f"found {main_classes}"
        )
    java_options = config.sections.get("JavaOptions", {}).get("java-options", [])
    expected_version = f"-Djpackage.app-version={version}"
    if expected_version not in java_options:
        fail(f"launcher configuration is missing Java option '{expected_version}'")
    arguments: list[str] = []
    for value in config.sections.get("ArgOptions", {}).get("arguments", []):
        arguments.extend(value.split())
    if arguments:
        fail(f"launcher configuration must not declare default arguments: {arguments}")
    return resolve_launcher_classpath(config, app_directory)


def load_runtime_release(runtime_home: Path) -> tuple[str, set[str]]:
    release = runtime_home / "release"
    if not release.is_file():
        fail(f"missing runtime release file {release}")
    try:
        release_text = release.read_text(encoding="utf-8")
    except OSError as error:
        fail(f"unable to read runtime release file {release}: {error}")

    java_version = None
    modules_line = None
    for line in release_text.splitlines():
        if line.startswith("JAVA_VERSION="):
            java_version = line.split("=", 1)[1].strip().strip('"')
        elif line.startswith("MODULES="):
            modules_line = line.split("=", 1)[1].strip().strip('"')
    if java_version is None or not (java_version == "21" or java_version.startswith("21.")):
        fail(f"runtime does not declare a Java 21 version in {release}: {java_version!r}")
    if modules_line is None:
        fail(f"runtime release file does not declare modules: {release}")
    modules = set(modules_line.split())
    missing_modules = sorted(REQUIRED_MODULES - modules)
    if missing_modules:
        fail(f"bundled runtime is missing required modules: {missing_modules}")
    return java_version, modules


def parse_manifest_main_attributes(manifest_text: str) -> dict[str, str]:
    main_lines: list[str] = []
    for line in manifest_text.splitlines():
        if line == "":
            break
        if line.startswith(" "):
            if not main_lines:
                fail("manifest continuation line appears before any attribute")
            main_lines[-1] += line[1:]
        else:
            main_lines.append(line)
    attributes: dict[str, str] = {}
    for line in main_lines:
        if ":" not in line:
            fail(f"malformed manifest attribute line: {line!r}")
        name, value = line.split(":", 1)
        name = name.strip().lower()
        if not name:
            fail(f"manifest attribute line has an empty name: {line!r}")
        attributes[name] = value.strip()
    return attributes


def verify_plugin_jar(plugin_jar: Path) -> dict[str, str]:
    if not plugin_jar.is_file():
        fail(f"missing shipped plugin {plugin_jar}")
    try:
        with zipfile.ZipFile(plugin_jar) as archive:
            try:
                manifest_text = archive.read("META-INF/MANIFEST.MF").decode("utf-8")
            except KeyError:
                fail(f"plugin {plugin_jar} is missing META-INF/MANIFEST.MF")
            except UnicodeDecodeError as error:
                fail(f"plugin manifest in {plugin_jar} is not valid UTF-8: {error}")
            attributes = parse_manifest_main_attributes(manifest_text)
            version_text = attributes.get("plugin-version")
            if version_text is None:
                fail(f"plugin manifest in {plugin_jar} is missing Plugin-Version")
            try:
                version = Decimal(version_text.strip())
            except InvalidOperation:
                fail(f"plugin manifest in {plugin_jar} has an invalid Plugin-Version: {version_text!r}")
            if not version.is_finite() or version != PLUGIN_INTERFACE_VERSION:
                fail(
                    f"plugin manifest in {plugin_jar} declares Plugin-Version {version_text!r}, "
                    f"expected {PLUGIN_INTERFACE_VERSION}"
                )
            activator = attributes.get("plugin-activator", "").strip()
            if not activator:
                fail(f"plugin manifest in {plugin_jar} is missing a non-empty Plugin-Activator")
            class_entry = activator.replace(".", "/") + ".class"
            if class_entry not in archive.namelist():
                fail(f"plugin activator class {activator} is missing from {plugin_jar.name}")
    except zipfile.BadZipFile as error:
        fail(f"unable to read plugin JAR {plugin_jar}: {error}")
    return {"pluginVersion": str(version), "pluginActivator": activator}


def verify_no_bootloader_content(app_jars: dict[str, Path]) -> None:
    for jar_name, jar in sorted(app_jars.items()):
        try:
            with zipfile.ZipFile(jar) as archive:
                entries = archive.namelist()
        except zipfile.BadZipFile as error:
            fail(f"unable to read application JAR {jar_name}: {error}")
        for entry in entries:
            if entry.startswith("jgnash/bootloader/") or entry.endswith("bootloader.properties"):
                fail(f"runtime JavaFX downloader content remains in {jar_name}: {entry}")


def verify_structure(args: argparse.Namespace, image: Path) -> dict:
    launcher = image / args.launcher
    if not launcher.is_file():
        fail(f"missing launcher {launcher}")
    if args.target != "windows-x64" and not os.access(launcher, os.X_OK):
        fail(f"launcher is not executable: {launcher}")

    runtime_home = image / args.runtime_home
    if not runtime_home.is_dir():
        fail(f"missing runtime home directory {runtime_home}")
    java_version, modules = load_runtime_release(runtime_home)

    app_directory = image / args.app_jars
    if not app_directory.is_dir():
        fail(f"missing application jar directory {app_directory}")
    app_jars = {jar.name: jar for jar in app_directory.glob("*.jar")}
    main_jar = app_jars.get(f"jgnash-fx-{args.version}.jar")
    if main_jar is None:
        fail(f"missing main jar jgnash-fx-{args.version}.jar in {app_directory}")
    for module in REQUIRED_APP_JARS:
        jar_name = f"jgnash-{module}-{args.version}.jar"
        if jar_name not in app_jars:
            fail(f"missing application jar {jar_name}")
    if f"mt940-{args.version}.jar" in app_jars:
        fail("the mt940 plugin must not be bundled on the application classpath")
    verify_no_bootloader_content(app_jars)

    expected_fx = {
        f"javafx-{module}-{args.javafx_version}-{args.fx_classifier}.jar"
        for module in JAVAFX_MODULES
    }
    missing_fx = sorted(expected_fx - set(app_jars))
    if missing_fx:
        fail(f"missing host JavaFX jars in image: {missing_fx}")
    for jar_name in app_jars:
        if jar_name.startswith("javafx-") and jar_name not in expected_fx:
            fail(f"unexpected JavaFX jar in image: {jar_name}")
    for item in app_directory.iterdir():
        if not item.is_file():
            continue
        if item.name.lower().endswith(".jar") and not item.name.endswith(".jar"):
            fail(f"case-variant JAR entry in image: {item.name}")

    graphics_jar = app_jars[f"javafx-graphics-{args.javafx_version}-{args.fx_classifier}.jar"]
    with zipfile.ZipFile(graphics_jar) as archive:
        if args.glass_entry not in archive.namelist():
            fail(f"host JavaFX native library {args.glass_entry} is missing from {graphics_jar.name}")

    cfg_files = sorted(app_directory.glob("*.cfg"))
    if len(cfg_files) != 1:
        fail(f"expected one jpackage launcher configuration in {app_directory}, found {len(cfg_files)}")
    try:
        cfg_text = cfg_files[0].read_text(encoding="utf-8")
    except OSError as error:
        fail(f"unable to read launcher configuration {cfg_files[0]}: {error}")
    config = parse_launcher_config(cfg_text)
    classpath = validate_launcher_config(config, app_directory, args.version)

    plugin_info = verify_plugin_jar(image / args.plugin_dir / args.plugin_jar)

    docs_directory = image / args.docs_dir
    for name in DOCS:
        document = docs_directory / name
        if not document.is_file() or document.stat().st_size == 0:
            fail(f"missing bundled documentation {document}")

    return {
        "launcher": args.launcher,
        "launcherConfig": cfg_files[0].name,
        "launcherClasspathEntries": len(classpath),
        "javaVersion": java_version,
        "runtimeModules": len(modules),
        "applicationJars": len(app_jars),
        "javafxJars": sorted(name for name in app_jars if name.startswith("javafx-")),
        "pluginVersion": plugin_info["pluginVersion"],
        "pluginActivator": plugin_info["pluginActivator"],
    }


def verify_stats(args: argparse.Namespace, image: Path) -> dict[str, dict[str, int]]:
    runtime = image / args.runtime_dir
    app = image / args.app_jars
    return {
        "total": {"bytes": directory_size(image)},
        "runtime": {"bytes": directory_size(runtime)},
        "appJars": {"bytes": directory_size(app)},
    }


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


def isolated_environment(home: Path) -> dict[str, str]:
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


def rewrite_cfg_for_probe(
    cfg_text: str,
    cfg_bytes: bytes,
    config: LauncherConfig,
    *,
    main_class: str = PROBE_CLASS,
    classpath_entries: tuple[str, ...] = (PROBE_JAR,),
) -> bytes:
    application = config.sections.get("Application")
    if application is None:
        fail("launcher configuration is missing the [Application] section")
    configured_entries = application.get("app.classpath", [])
    if not configured_entries:
        fail("launcher configuration has no app.classpath entries")
    first_entry = configured_entries[0]
    if first_entry.startswith("$APPDIR\\"):
        separator = "\\"
    elif first_entry.startswith("$APPDIR/"):
        separator = "/"
    else:
        fail(f"unexpected launcher classpath separator in {first_entry!r}")
    newline = "\r\n" if b"\r\n" in cfg_bytes else "\n"
    rewritten: list[str] = []
    replaced_main_class = False
    for line in cfg_text.splitlines():
        if line.strip().startswith("app.mainclass="):
            if replaced_main_class:
                fail("launcher configuration has more than one app.mainclass entry")
            rewritten.append(f"app.mainclass={main_class}")
            for entry in classpath_entries:
                rewritten.append(f"app.classpath=$APPDIR{separator}{entry}")
            replaced_main_class = True
        else:
            rewritten.append(line)
    if not replaced_main_class:
        fail("launcher configuration is missing app.mainclass")
    return (newline.join(rewritten) + newline).encode("utf-8")


def parse_probe_output(output: str) -> tuple[dict[str, str], list[str]]:
    values: dict[str, str] = {}
    plugins: list[str] = []
    for raw in output.splitlines():
        line = raw.strip()
        if line.startswith("PROBE_PLUGIN="):
            plugins.append(line.split("=", 1)[1].strip())
        elif line.startswith("PROBE_") and "=" in line:
            key, value = line.split("=", 1)
            values[key] = value.strip()
    return values, plugins


def verify_payload_smoke(args: argparse.Namespace, image: Path, structure: dict) -> str:
    javac = Path(args.java_home) / "bin" / ("javac.exe" if args.target.startswith("windows") else "javac")
    if not javac.is_file():
        fail(f"Java 21 compiler is unavailable under {args.java_home}")

    with tempfile.TemporaryDirectory(prefix="jgnash-native-smoke-") as directory:
        root = Path(directory)
        probe_home = root / "home"
        environment = isolated_environment(probe_home)
        sentinel_path, sentinel_bytes = write_preference_sentinel(probe_home)
        smoke_image = root / "image"
        try:
            shutil.copytree(image, smoke_image)
        except OSError as error:
            fail(f"unable to copy the packaged image for the payload probe: {error}")

        copied_app_directory = smoke_image / args.app_jars
        cfg_files = sorted(copied_app_directory.glob("*.cfg"))
        if len(cfg_files) != 1:
            fail(f"expected one launcher configuration in the copied image, found {len(cfg_files)}")
        cfg_path = cfg_files[0]
        cfg_bytes = cfg_path.read_bytes()
        cfg_text = cfg_bytes.decode("utf-8")
        config = parse_launcher_config(cfg_text)
        validate_launcher_config(config, copied_app_directory, args.version)

        source = root / f"{PROBE_CLASS}.java"
        source.write_text(PROBE_SOURCE, encoding="utf-8")
        classes = root / "classes"
        classes.mkdir()
        compile_result = run([str(javac), "-d", str(classes), str(source)])
        if compile_result.returncode != 0:
            fail(f"payload probe failed to compile:\n{compile_result.stdout}\n{compile_result.stderr}")

        probe_jar = copied_app_directory / PROBE_JAR
        with zipfile.ZipFile(probe_jar, "w", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n\n")
            for class_file in sorted(classes.rglob("*.class")):
                archive.write(class_file, class_file.relative_to(classes).as_posix())

        cfg_path.write_bytes(rewrite_cfg_for_probe(cfg_text, cfg_bytes, config))

        copied_launcher = smoke_image / args.launcher
        result = run([str(copied_launcher), "--version"], env=environment)
        if result.returncode != 0:
            fail(
                f"payload probe failed with exit code {result.returncode}:\n"
                f"{result.stdout}\n{result.stderr}"
            )
        if "NATIVE_IMAGE_PROBE: PASS" not in result.stdout:
            fail(f"payload probe produced unexpected output:\n{result.stdout}\n{result.stderr}")
        if not sentinel_path.is_file() or sentinel_path.read_bytes() != sentinel_bytes:
            fail("payload probe modified the host preference sentinel")

        values, plugins = parse_probe_output(result.stdout)
        if values.get("PROBE_JAVA_VERSION") != "21":
            fail(f"payload probe did not run on Java 21: {result.stdout}")
        if not same_path(values.get("PROBE_JAVA_HOME", ""), smoke_image / args.runtime_home):
            fail(
                f"payload probe did not use the bundled runtime home "
                f"{smoke_image / args.runtime_home}: {values.get('PROBE_JAVA_HOME')!r}"
            )
        if not same_path(values.get("PROBE_USER_HOME", ""), probe_home):
            fail(
                f"payload probe did not isolate user.home to {probe_home}: "
                f"{values.get('PROBE_USER_HOME')!r}"
            )
        if not same_path(values.get("PROBE_JAVAFX_CACHEDIR", ""), probe_home / "javafx-cache"):
            fail(
                f"payload probe did not isolate javafx.cachedir to "
                f"{probe_home / 'javafx-cache'}: {values.get('PROBE_JAVAFX_CACHEDIR')!r}"
            )
        cache_files = [path.name for path in (probe_home / "javafx-cache").rglob("*") if path.is_file()]
        if not any(name in {"libglass.so", "glass.dll", "libglass.dylib"} for name in cache_files):
            fail(f"payload probe did not extract the JavaFX native library into the temporary cache: {cache_files}")
        expected_plugins = [structure["pluginActivator"]]
        if plugins != expected_plugins:
            fail(f"payload probe loaded plugins {plugins}, expected {expected_plugins}")
    return "native payload smoke passed through the bundled launcher and runtime"


def verify_first_run(args: argparse.Namespace, image: Path, structure: dict) -> str:
    javac = Path(args.java_home) / "bin" / ("javac.exe" if args.target.startswith("windows") else "javac")
    if not javac.is_file():
        fail(f"Java 21 compiler is unavailable under {args.java_home}")
    monocle_value = getattr(args, "monocle_jar", None)
    if monocle_value is None:
        fail("first-run smoke requires --monocle-jar")
    monocle = Path(monocle_value)
    if not monocle.is_file():
        fail(f"Monocle headless JavaFX jar does not exist: {monocle}")

    with tempfile.TemporaryDirectory(prefix="jgnash-native-first-run-") as directory:
        root = Path(directory)
        probe_home = root / "home"
        environment = isolated_environment(probe_home)
        sentinel_path, sentinel_bytes = write_preference_sentinel(probe_home)
        smoke_image = root / "image"
        try:
            shutil.copytree(image, smoke_image)
        except OSError as error:
            fail(f"unable to copy the packaged image for the first-run probe: {error}")

        source = root / f"{FIRST_RUN_PROBE_CLASS}.java"
        source.write_text(FIRST_RUN_PROBE_SOURCE, encoding="utf-8")
        classes = root / "classes"
        classes.mkdir()
        compile_result = run([str(javac), "-d", str(classes), str(source)])
        if compile_result.returncode != 0:
            fail(
                f"first-run probe failed to compile:\n"
                f"{compile_result.stdout}\n{compile_result.stderr}"
            )
        probe_jar = root / FIRST_RUN_PROBE_JAR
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

        copied_launcher = smoke_image / args.launcher
        result = run([str(copied_launcher)], env=environment)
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
        fields = dict(item.split("=", 1) for item in detail.split() if "=" in item)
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
        expected_plugins = [structure["pluginActivator"]]
        if plugins != expected_plugins:
            fail(f"offline first-run smoke loaded plugins {plugins}, expected {expected_plugins}")
        cache_files = [
            path.name for path in (probe_home / "javafx-cache").rglob("*") if path.is_file()
        ]
        if not cache_files:
            fail("offline first-run smoke did not populate the isolated JavaFX cache")
        network = fields.get("networkDenied", "unknown")
    return (
        f"offline first-run smoke showed the application window with plugin "
        f"{structure['pluginActivator']} (networkDenied={network})"
    )


def verify_launcher(args: argparse.Namespace, image: Path) -> str:
    launcher = image / args.launcher
    with tempfile.TemporaryDirectory(prefix="jgnash-native-launcher-") as directory:
        environment = isolated_environment(Path(directory))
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
        if help_result.returncode != 0 or not help_result.stdout.strip():
            fail(
                f"launcher --help failed with exit code {help_result.returncode}:\n"
                f"{help_result.stdout}\n{help_result.stderr}"
            )
        if "--bypassBootloader" in help_result.stdout:
            fail("launcher --help still advertises the removed --bypassBootloader option")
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
    parser.add_argument("--runtime-home", required=True)
    parser.add_argument("--fx-classifier", required=True)
    parser.add_argument("--glass-entry", required=True)
    parser.add_argument("--java-home", required=True)
    parser.add_argument("--monocle-jar", required=True, type=Path)
    parser.add_argument("--report", required=True, type=Path)
    args = parser.parse_args()

    image = args.image.resolve()
    if not image.is_dir():
        fail(f"image directory does not exist: {image}")

    structure = verify_structure(args, image)
    sizes = verify_stats(args, image)
    payload_smoke = verify_payload_smoke(args, image, structure)
    first_run = verify_first_run(args, image, structure)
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
        "checks": {
            "payloadSmoke": payload_smoke,
            "firstRunSmoke": first_run,
            "launcherSmoke": launcher_smoke,
        },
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
        f"{payload_smoke}; {first_run}; {launcher_smoke}."
    )


if __name__ == "__main__":
    try:
        main()
    except VerificationError as error:
        raise SystemExit(f"Native image verification failed: {error}")
    except subprocess.TimeoutExpired as exception:
        raise SystemExit(f"Native image verification failed: timed out running {exception.cmd}")
