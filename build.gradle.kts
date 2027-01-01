plugins {
    alias(libs.plugins.dependency.updates)
    id("jgnash.java-conventions")
}

allprojects {
    apply(from = rootProject.file("gradle/dependency-policy.gradle.kts"))
}

tasks.named("test") {
    dependsOn(gradle.includedBuild("build-logic").task(":test"))
}

val pythonCommand = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
    "python"
} else {
    "python3"
}

val checkNativeImagePython = tasks.register("checkNativeImagePython") {
    group = "verification"
    description = "Checks that Python 3.9+ is available for packaged distribution verification"
    doLast {
        val process = try {
            ProcessBuilder(
                pythonCommand,
                "-c",
                "import sys; print(f'{sys.version_info[0]}.{sys.version_info[1]}'); " +
                    "raise SystemExit(0 if sys.version_info >= (3, 9) else 1)",
            ).redirectErrorStream(true).start()
        } catch (error: java.io.IOException) {
            throw GradleException(
                "Packaged distribution verification requires Python 3.9 or newer, but '$pythonCommand' " +
                    "was not found or could not be started. Install Python 3.9+ and ensure " +
                    "'$pythonCommand' is on PATH (python3 on Linux/macOS, python on Windows).",
                error,
            )
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        val exitCode = process.waitFor()
        if (exitCode != 0) {
            throw GradleException(
                "Packaged distribution verification requires Python 3.9 or newer, but '$pythonCommand' " +
                    "reported '$output' (exit code $exitCode). Install Python 3.9+ and ensure " +
                    "'$pythonCommand' is on PATH.",
            )
        }
    }
}

val testNativeImageVerifier = tasks.register<Exec>("testNativeImageVerifier") {
    group = "verification"
    description = "Runs unit tests for the distribution and native image verifiers"
    dependsOn(checkNativeImagePython)
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine(pythonCommand, "-m", "unittest", "discover", "-s", "gradle/tests", "-v")
}

tasks.named("check") {
    dependsOn(gradle.includedBuild("build-logic").task(":test"))
    dependsOn(testNativeImageVerifier)
}
