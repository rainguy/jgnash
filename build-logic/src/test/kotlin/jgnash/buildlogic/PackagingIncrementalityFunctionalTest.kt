package jgnash.buildlogic

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class PackagingIncrementalityFunctionalTest {
    @TempDir
    lateinit var projectDirectory: Path

    private val target = "windows-x64"
    private val version = "1.0"
    private val zipRoot = "jGnash-$version-$target"
    private val cargoTarget by lazy {
        val rustc = ProcessBuilder("rustc", "-vV").redirectErrorStream(true).start()
        val version = rustc.inputStream.bufferedReader().use { it.readText() }
        check(rustc.waitFor() == 0) { version }
        version.lineSequence().single { it.startsWith("host: ") }.removePrefix("host: ").trim()
    }
    private val executableSuffix get() = if ("-windows-" in cargoTarget) ".exe" else ""
    private val launcherPath get() = "rust-launcher/target/$cargoTarget/release/jGnash$executableSuffix"
    private val redirectedTarget get() = projectDirectory.resolve("redirected cargo target")

    @Test
    fun `production ZIP graph restages renamed dependencies and rebuilt Cargo launcher without clean`() {
        writeFixture()
        writeJar("lib-a-1.jar")
        writeJar("javafx-base-test-win.jar")
        writeJar("javafx-base-test-linux.jar")
        writeText("rust-launcher/gnome-money.ico", "fixture-icon-version-one")

        val initial = runner().build()
        assertEquals(TaskOutcome.SUCCESS, initial.task(":app:writeExpectedDistributionJars")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, initial.task(":app:buildWindowsLauncher")?.outcome)
        assertRuntimeJars("lib-a-1.jar")
        val firstLauncher = assertPackagedLauncher("fixture-icon-version-one")
        assertFalse(Files.exists(redirectedTarget), "Cargo must ignore the inherited target directory")

        // A basename change must invalidate the manifest even when the jar bytes are identical.
        Files.move(projectDirectory.resolve("app/jars/lib-a-1.jar"), projectDirectory.resolve("app/jars/lib-a-2.jar"))
        val renamed = runner().build()
        assertEquals(TaskOutcome.SUCCESS, renamed.task(":app:writeExpectedDistributionJars")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, renamed.task(":app:stageDistributionWindowsX64")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, renamed.task(":app:distZipWindowsX64")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, renamed.task(":app:buildWindowsLauncher")?.outcome)
        assertRuntimeJars("lib-a-2.jar")
        assertArrayEquals(firstLauncher, assertPackagedLauncher("fixture-icon-version-one"))

        writeText("rust-launcher/gnome-money.ico", "fixture-icon-version-two")
        val resourceChanged = runner().build()
        assertEquals(TaskOutcome.SUCCESS, resourceChanged.task(":app:buildWindowsLauncher")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, resourceChanged.task(":app:stageDistributionWindowsX64")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, resourceChanged.task(":app:distZipWindowsX64")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, resourceChanged.task(":app:writeExpectedDistributionJars")?.outcome)
        assertRuntimeJars("lib-a-2.jar")
        val rebuiltLauncher = assertPackagedLauncher("fixture-icon-version-two")
        assertFalse(rebuiltLauncher.contentEquals(firstLauncher))
        assertFalse(rebuiltLauncher.decodeToString().contains("fixture-icon-version-one"))

        writeText("rust-launcher/target/unrelated.bin", "not a build input")
        val targetChanged = runner().build()
        for (task in listOf("buildWindowsLauncher", "stageDistributionWindowsX64", "distZipWindowsX64")) {
            assertEquals(TaskOutcome.UP_TO_DATE, targetChanged.task(":app:$task")?.outcome, task)
        }
        assertArrayEquals(rebuiltLauncher, assertPackagedLauncher("fixture-icon-version-two"))
    }

    @Test
    fun `production ZIP graph fails when Cargo succeeds without the expected launcher`() {
        writeFixture(binaryName = "unexpected-launcher")
        writeText("rust-launcher/gnome-money.ico", "fixture-icon")

        val failure = runner().buildAndFail()

        assertEquals(TaskOutcome.FAILED, failure.task(":app:buildWindowsLauncher")?.outcome)
        assertTrue(failure.output.contains("Cargo did not produce the expected launcher"))
        assertTrue(Files.isRegularFile(projectDirectory.resolve(
            "rust-launcher/target/$cargoTarget/release/unexpected-launcher$executableSuffix",
        )), "Cargo compiled the fixture successfully")
        assertFalse(Files.exists(projectDirectory.resolve("dist/jgnash-$version-$target-bin.zip")))
    }

    private fun writeFixture(binaryName: String = "jGnash") {
        writeText("settings.gradle.kts", """
            rootProject.name = "packaging-incrementality-fixture"
            include(":app", ":mt940")
        """.trimIndent())
        writeText("app/build.gradle.kts", """
            import jgnash.buildlogic.NativePlatform
            import jgnash.buildlogic.registerPlatformDistributions

            plugins {
                id("jgnash.java-conventions") apply false
                application
            }
            version = "$version"
            dependencies { runtimeOnly(fileTree("jars") { include("*.jar") }) }
            registerPlatformDistributions(
                NativePlatform.windowsX64, version.toString(), configurations.runtimeClasspath.get(),
                windowsCargoTarget = "$cargoTarget",
            )
        """.trimIndent())
        writeText("mt940/build.gradle.kts", "plugins { java }; version = \"$version\"\n")
        writeText("rust-launcher/Cargo.toml", """
            [package]
            name = "packaging-fixture"
            version = "0.1.0"
            edition = "2021"

            [[bin]]
            name = "$binaryName"
            path = "src/main.rs"
        """.trimIndent())
        writeText("rust-launcher/Cargo.lock", """
            version = 3

            [[package]]
            name = "packaging-fixture"
            version = "0.1.0"
        """.trimIndent())
        writeText("rust-launcher/build.rs", """
            fn main() {
                println!("cargo:rerun-if-changed=gnome-money.ico");
                let resource = std::fs::read_to_string("gnome-money.ico").unwrap();
                println!("cargo:rustc-env=FIXTURE_ICON={resource}");
            }
        """.trimIndent())
        writeText("rust-launcher/src/main.rs", """
            fn main() {
                println!("{}", env!("FIXTURE_ICON"));
            }
        """.trimIndent())
    }

    private fun writeJar(name: String) {
        val path = projectDirectory.resolve("app/jars/$name")
        Files.createDirectories(path.parent)
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            zip.putNextEntry(ZipEntry("payload.txt"))
            zip.write("test payload".toByteArray())
            zip.closeEntry()
        }
    }

    private fun writeText(relative: String, contents: String) {
        val path = projectDirectory.resolve(relative)
        Files.createDirectories(path.parent)
        Files.writeString(path, contents)
    }

    private fun assertRuntimeJars(dependency: String) {
        val expected = listOf("app-$version.jar", "javafx-base-test-win.jar", dependency)
        val manifest = projectDirectory.resolve("app/build/platform-distributions/$target-expected-jars.txt")
        assertEquals(expected, Files.readAllLines(manifest))
        distributionZip().use { zip ->
            val libraries = zip.entries().asSequence().filterNot { it.isDirectory }
                .map { it.name }.filter { it.startsWith("$zipRoot/lib/") }.sorted().toList()
            assertEquals(expected.map { "$zipRoot/lib/$it" }, libraries)
        }
    }

    private fun assertPackagedLauncher(resource: String): ByteArray {
        val packagedBytes = distributionZip().use { zip ->
            zip.getInputStream(checkNotNull(zip.getEntry("$zipRoot/jGnash.exe"))).use { it.readBytes() }
        }
        val staged = "app/build/platform-distributions/$target/$zipRoot/jGnash.exe"
        assertArrayEquals(Files.readAllBytes(projectDirectory.resolve(staged)), packagedBytes)
        assertArrayEquals(Files.readAllBytes(projectDirectory.resolve(launcherPath)), packagedBytes)
        assertTrue(packagedBytes.decodeToString().contains(resource), "packaged executable must embed $resource")
        return packagedBytes
    }

    private fun distributionZip(): ZipFile =
        ZipFile(projectDirectory.resolve("dist/jgnash-$version-$target-bin.zip").toFile())

    private fun runner(): GradleRunner = GradleRunner.create()
        .withProjectDir(projectDirectory.toFile())
        .withPluginClasspath()
        .withEnvironment(System.getenv().toMutableMap().apply {
            put("CARGO_BUILD_TARGET", "invalid-inherited-target")
            put("CARGO_NET_OFFLINE", "true")
            put("CARGO_TARGET_DIR", redirectedTarget.toString())
        })
        .withArguments(
            ":app:writeExpectedDistributionJars", ":app:distZipWindowsX64", "-Pjgnash.distDir=dist",
            "--offline", "--stacktrace", "--warning-mode=fail",
        )
}
