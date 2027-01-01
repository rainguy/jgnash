"""Shared Java source for the offline first-run smoke probe.

The probe installs a network-denying SecurityManager, configures the Monocle
headless JavaFX platform, and invokes the packaged application entry point
``jgnash.app.jGnash.main``. It inspects the running first-run window on the
JavaFX thread and records the observed UI state and loaded plugins.
"""

from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

FIRST_RUN_PROBE_CLASS = "FirstRunProbe"
FIRST_RUN_PROBE_JAR = "first-run-probe.jar"
FIRST_RUN_PROBE_MARKER = "FIRST_RUN_SMOKE:"
PREFERENCE_SENTINEL_KEY = "smoke-sentinel"
PREFERENCE_SENTINEL_VALUE = "host-preference-sentinel"


class PreferenceSentinelError(ValueError):
    """The file-backed preferences control failed."""


PREFERENCE_SENTINEL_SOURCE = """import java.util.prefs.Preferences;

class PreferenceSentinel {
    public static void main(String[] args) throws Exception {
        Preferences root = Preferences.userRoot();
        if (!root.getClass().getName().equals("java.util.prefs.FileSystemPreferences")) {
            throw new IllegalStateException("Expected the file-backed Java Preferences backend");
        }
        Preferences node = root.node("jgnash");
        if (args[0].equals("seed")) {
            node.put(args[1], args[2]);
            node.flush();
        } else if (!args[2].equals(node.get(args[1], null))) {
            throw new IllegalStateException("The default backend could not read the sentinel");
        }
    }
}
"""


def seed_preference_sentinel(
    java_home: Path, workspace: Path, home: Path,
) -> tuple[Path, bytes] | None:
    """Seed and reopen a file-backed preference using separate, isolated JVMs."""
    if sys.platform != "linux":
        # Windows and macOS use OS-native preferences, not the Linux .java
        # directory. Never seed the registry or macOS preference domains.
        return None

    home = home.resolve()
    source = workspace / "PreferenceSentinel.java"
    source.write_text(PREFERENCE_SENTINEL_SOURCE, encoding="utf-8")
    environment = os.environ.copy()
    for key in ("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"):
        environment.pop(key, None)
    environment["HOME"] = str(home)
    command = [str(java_home / "bin" / "java"), f"-Duser.home={home}", str(source)]
    for action in ("seed", "read"):
        result = subprocess.run(
            [*command, action, PREFERENCE_SENTINEL_KEY, PREFERENCE_SENTINEL_VALUE],
            env=environment, capture_output=True, encoding="utf-8", errors="replace", timeout=30,
        )
        if result.returncode != 0:
            raise PreferenceSentinelError(
                f"Java Preferences could not {action} the sentinel:\n{result.stdout}\n{result.stderr}"
            )
    path = home / ".java" / ".userPrefs" / "jgnash" / "prefs.xml"
    if not path.is_file():
        raise PreferenceSentinelError("Java Preferences did not create the sentinel file")
    return path, path.read_bytes()


def verify_preference_sentinel(sentinel: tuple[Path, bytes] | None) -> str:
    """Check the file-backed control was not touched by the packaged smoke."""
    if sentinel is None:
        return "in-memory preferences; OS-native preference store not seeded"
    path, original = sentinel
    if not path.is_file() or path.read_bytes() != original:
        raise PreferenceSentinelError("offline first-run smoke modified the host preference sentinel")
    return "in-memory preferences; file-backed sentinel readable by default backend and unchanged"


FIRST_RUN_PROBE_SOURCE = r"""import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.Permission;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarFile;
import java.util.prefs.Preferences;

public class FirstRunProbe {
    private static volatile String deniedNetwork;

    private static void failAndHalt(String message) {
        System.out.println("FIRST_RUN_SMOKE: FAIL " + message);
        System.out.flush();
        System.err.println("FIRST_RUN_SMOKE: FAIL " + message);
        Runtime.getRuntime().halt(1);
    }

    private static Object invokeStatic(Class<?> type, String method) throws Exception {
        Method target = type.getMethod(method);
        return target.invoke(null);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static String inspectApplication() {
        try {
            Class<?> mainViewClass = Class.forName("jgnash.uifx.views.main.MainView");
            Object mainView = invokeStatic(mainViewClass, "getInstance");
            if (mainView == null) {
                return null;
            }
            Object stage = getField(mainView, "primaryStage");
            if (stage == null) {
                return null;
            }
            Method isShowing = stage.getClass().getMethod("isShowing");
            boolean showing = Boolean.TRUE.equals(isShowing.invoke(stage));
            Object scene = stage.getClass().getMethod("getScene").invoke(stage);
            boolean hasScene = false;
            if (scene != null) {
                Object root = scene.getClass().getMethod("getRoot").invoke(scene);
                hasScene = root != null;
            }
            Object menuBar = getField(mainView, "menuBar");
            Object tabViewPane = getField(mainView, "tabViewPane");
            Object statusBar = getField(mainView, "statusBar");
            Class<?> pluginFactory = Class.forName("jgnash.plugin.PluginFactory");
            List<?> plugins = (List<?>) invokeStatic(pluginFactory, "getPlugins");
            StringBuilder names = new StringBuilder();
            for (Object plugin : plugins) {
                if (names.length() > 0) {
                    names.append(',');
                }
                names.append(plugin.getClass().getName());
            }
            Preferences preferences = Preferences.userRoot();
            String prefsRoot = preferences.getClass().getName();
            boolean prefsIsolated = "jgnash.util.prefs.MapBasedPreferences".equals(prefsRoot);
            String prefsSentinel = preferences.node("jgnash")
                    .get("smoke-sentinel", "none");
            boolean ok = showing && hasScene && menuBar != null && tabViewPane != null
                    && statusBar != null && !plugins.isEmpty() && prefsIsolated
                    && "none".equals(prefsSentinel);
            StringBuilder result = new StringBuilder();
            result.append(ok ? "PASS" : "FAIL");
            result.append(" stageShowing=").append(showing);
            result.append(" scene=").append(hasScene);
            result.append(" menuBar=").append(menuBar != null);
            result.append(" tabViewPane=").append(tabViewPane != null);
            result.append(" statusBar=").append(statusBar != null);
            result.append(" plugins=").append(names);
            result.append(" networkDenied=").append(deniedNetwork == null ? "none" : deniedNetwork);
            result.append(" prefsRoot=").append(prefsRoot);
            result.append(" prefsIsolated=").append(prefsIsolated);
            result.append(" prefsSentinel=").append(prefsSentinel);
            return result.toString();
        } catch (Throwable error) {
            StringBuilder result = new StringBuilder("FAIL inspection error " + error);
            Throwable cause = error.getCause();
            while (cause != null) {
                result.append(" / ").append(cause);
                cause = cause.getCause();
            }
            return result.toString();
        }
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) throws Exception {
        String monocle = System.getProperty("firstRunProbe.monocle");
        if (monocle == null || monocle.isEmpty()) {
            throw new IllegalStateException("firstRunProbe.monocle system property is required");
        }
        instrumentation.appendToSystemClassLoaderSearch(new JarFile(monocle));
        configureProbe();
    }

    public static void main(String[] args) {
        configureProbe();
        try {
            Class<?> application = Class.forName("jgnash.app.jGnash");
            Method main = application.getMethod("main", String[].class);
            main.invoke(null, (Object) new String[0]);
        } catch (Throwable error) {
            failAndHalt("application launch threw " + error);
        }
        failAndHalt("application main returned before the first-run smoke completed");
    }

    private static void configureProbe() {
        System.setProperty(
                "java.util.prefs.PreferencesFactory",
                "jgnash.util.prefs.MapPreferencesFactory");
        System.setProperty("glass.platform", "Monocle");
        System.setProperty("monocle.platform", "Headless");
        System.setProperty("prism.order", "sw");
        System.setProperty("prism.text", "t2k");
        System.setSecurityManager(new SecurityManager() {
            @Override
            public void checkPermission(Permission permission) {
            }

            @Override
            public void checkPermission(Permission permission, Object context) {
            }

            @Override
            public void checkConnect(String host, int port) {
                deniedNetwork = host + ":" + port;
                throw new SecurityException("Offline first-run probe denied network connection: " + host + ":" + port);
            }

            @Override
            public void checkConnect(String host, int port, Object context) {
                deniedNetwork = host + ":" + port;
                throw new SecurityException("Offline first-run probe denied network connection: " + host + ":" + port);
            }

            @Override
            public void checkListen(int port) {
                deniedNetwork = "listen:" + port;
                throw new SecurityException("Offline first-run probe denied network listen on port " + port);
            }

            @Override
            public void checkAccept(String host, int port) {
                deniedNetwork = "accept:" + host + ":" + port;
                throw new SecurityException("Offline first-run probe denied network accept on " + host + ":" + port);
            }
        });

        Thread watchdog = new Thread(() -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (System.nanoTime() < deadline) {
                try {
                    Class<?> platform = Class.forName("javafx.application.Platform");
                    Method runLater = platform.getMethod("runLater", Runnable.class);
                    CountDownLatch latch = new CountDownLatch(1);
                    AtomicReference<String> result = new AtomicReference<>();
                    runLater.invoke(null, (Runnable) () -> {
                        try {
                            result.set(inspectApplication());
                        } finally {
                            latch.countDown();
                        }
                    });
                    if (latch.await(10, TimeUnit.SECONDS)) {
                        String status = result.get();
                        if (status != null && (status.startsWith("PASS") || status.startsWith("FAIL"))) {
                            System.out.println("FIRST_RUN_SMOKE: " + status);
                            System.out.flush();
                            if (status.startsWith("PASS")) {
                                Method exit = platform.getMethod("exit");
                                exit.invoke(null);
                                Thread.sleep(5000);
                                failAndHalt("application did not exit after platform exit");
                            } else {
                                Runtime.getRuntime().halt(1);
                            }
                            return;
                        }
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    return;
                }
            }
            failAndHalt("timed out waiting for the application first-run window");
        }, "first-run-smoke-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }
}
"""


def parse_first_run_smoke(output: str) -> str:
    """Return the first-run marker detail from process output or raise ValueError."""
    for raw in output.splitlines():
        line = raw.strip()
        if line.startswith(FIRST_RUN_PROBE_MARKER):
            return line[len(FIRST_RUN_PROBE_MARKER):].strip()
    raise ValueError("first-run smoke did not report a FIRST_RUN_SMOKE marker")
