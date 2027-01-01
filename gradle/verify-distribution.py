#!/usr/bin/env python3
"""Verify a per-platform jGnash distribution ZIP for offline startup."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import tempfile
import zipfile
from pathlib import Path, PurePosixPath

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
    with zipfile.ZipFile(archive) as bundle:
        entries = {}
        for info in bundle.infolist():
            if info.is_dir():
                continue
            path = PurePosixPath(info.filename)
            if path.is_absolute() or ".." in path.parts or not path.parts:
                fail(f"unsafe ZIP entry: {info.filename}")
            if info.filename in entries:
                fail(f"duplicate ZIP entry: {info.filename}")
            entries[info.filename] = info
        for name, info in entries.items():
            target = destination.joinpath(*PurePosixPath(name).parts)
            target.parent.mkdir(parents=True, exist_ok=True)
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
    lib = root / "lib"
    if not lib.is_dir():
        fail(f"missing lib directory in {root}")
    jars = {path.name for path in lib.glob("*.jar")}

    for module in JAVAFX_MODULES:
        expected = f"javafx-{module}-{args.javafx_version}-{args.fx_classifier}.jar"
        if expected not in jars:
            fail(f"missing host JavaFX jar {expected}")
    for name in jars:
        if not name.startswith("javafx-"):
            continue
        if not name.endswith(f"-{args.fx_classifier}.jar"):
            fail(f"foreign JavaFX classifier in distribution: {name}")
        for classifier in FOREIGN_CLASSIFIERS:
            if classifier != args.fx_classifier and name.endswith(f"-{classifier}.jar"):
                fail(f"foreign JavaFX classifier {classifier} in distribution: {name}")

    app_jar = lib / f"jgnash-fx-{args.version}.jar"
    if not app_jar.is_file():
        fail(f"missing application jar {app_jar.name}")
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

    plugin_jar = root / "plugins" / f"mt940-{args.version}.jar"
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
        if (root / "jGnash.exe").exists():
            fail("Unix distribution must not contain the Windows launcher")

    return {
        "libJars": len(jars),
        "javafxJars": sorted(name for name in jars if name.startswith("javafx-")),
        "pluginActivator": activator,
    }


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


def verify_launchers(root: Path, args: argparse.Namespace) -> str:
    java_home = Path(args.java_home)
    with tempfile.TemporaryDirectory(prefix="jgnash-distribution-launcher-") as directory:
        environment = isolated_environment(Path(directory), java_home)
        if args.target.startswith("windows"):
            if os.name != "nt":
                return "Windows launcher execution skipped on non-Windows host"
            launcher = [["cmd.exe", "/c", str(root / "bin" / "jgnash.bat"), "--version"],
                        ["cmd.exe", "/c", str(root / "bin" / "jgnash.bat"), "--help"]]
        else:
            launcher = [[str(root / "jGnash"), "--version"], [str(root / "jGnash"), "--help"]]
        version_result = run(launcher[0], env=environment)
        if version_result.returncode != 0:
            fail(
                f"distribution launcher --version failed with exit code {version_result.returncode}:\n"
                f"{version_result.stdout}\n{version_result.stderr}"
            )
        expected_version = f"jGnash {args.version}"
        if expected_version not in version_result.stdout:
            fail(
                f"distribution launcher --version did not report '{expected_version}': "
                f"{version_result.stdout}"
            )
        help_result = run(launcher[1], env=environment)
        if help_result.returncode != 0 or not help_result.stdout.strip():
            fail(
                f"distribution launcher --help failed with exit code {help_result.returncode}:\n"
                f"{help_result.stdout}\n{help_result.stderr}"
            )
        if "--bypassBootloader" in help_result.stdout:
            fail("distribution launcher --help still advertises the removed --bypassBootloader option")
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
        offline_probe = verify_offline_probe(root, args, layout["pluginActivator"])
        launcher = verify_launchers(root, args)

    report = {
        "target": args.target,
        "version": args.version,
        "javafxVersion": args.javafx_version,
        "archive": str(archive),
        "archiveSha256": sha256(archive),
        "layout": layout,
        "checks": {"offlineProbe": offline_probe, "launcherSmoke": launcher},
    }
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(
        f"Verified {args.target} distribution ZIP: {layout['libJars']} lib jars, "
        f"{offline_probe}; {launcher}."
    )


if __name__ == "__main__":
    try:
        main()
    except VerificationError as error:
        raise SystemExit(f"Distribution verification failed: {error}")
    except subprocess.TimeoutExpired as exception:
        raise SystemExit(f"Distribution verification failed: timed out running {exception.cmd}")
