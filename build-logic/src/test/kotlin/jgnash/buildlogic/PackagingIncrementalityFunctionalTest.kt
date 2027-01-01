package jgnash.buildlogic

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class PackagingIncrementalityFunctionalTest {
    @TempDir
    lateinit var projectDirectory: Path

    @Test
    fun `renamed runtime jar and launcher resources invalidate packaging without clean`() {
        writeFixture()
        writeJar("lib-a-1.jar", "first")
        writeText("rust-launcher/Cargo.toml", "[package]\nname = \"jgnash\"\n")
        writeText("rust-launcher/src/main.rs", "fn main() {}\n")
        writeText("rust-launcher/build.rs", "fn main() {}\n")
        writeText("rust-launcher/gnome-money.ico", "icon-v1")
        writeText("rust-launcher/target/stale.bin", "stale")

        val initial = runner("writeExpectedDistributionJars", "platformZip", "buildWindowsLauncher").build()
        assertEquals(TaskOutcome.SUCCESS, initial.task(":writeExpectedDistributionJars")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, initial.task(":buildWindowsLauncher")?.outcome)
        assertEquals("lib-a-1.jar\n", readText("build/expected-jars.txt"))
        assertEquals(listOf("lib-a-1.jar"), zipEntries("build/dist/dist.zip"))
        assertTrue(readText("rust-launcher/target/release/jGnash.exe").contains("icon-v1"))

        writeJar("lib-a-2.jar", "second")
        Files.delete(projectDirectory.resolve("jars/lib-a-1.jar"))
        val renamed = runner("writeExpectedDistributionJars", "platformZip", "buildWindowsLauncher").build()
        assertEquals(TaskOutcome.SUCCESS, renamed.task(":writeExpectedDistributionJars")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, renamed.task(":platformZip")?.outcome)
        assertEquals("lib-a-2.jar\n", readText("build/expected-jars.txt"))
        assertEquals(listOf("lib-a-2.jar"), zipEntries("build/dist/dist.zip"))
        assertEquals(TaskOutcome.UP_TO_DATE, renamed.task(":buildWindowsLauncher")?.outcome)

        writeText("rust-launcher/gnome-money.ico", "icon-v2")
        val resourceChanged = runner("buildWindowsLauncher").build()
        assertEquals(TaskOutcome.SUCCESS, resourceChanged.task(":buildWindowsLauncher")?.outcome)
        assertTrue(readText("rust-launcher/target/release/jGnash.exe").contains("icon-v2"))
        assertFalse(readText("rust-launcher/target/release/jGnash.exe").contains("stale:"))

        writeText("rust-launcher/target/stale.bin", "ignored")
        val targetChanged = runner("buildWindowsLauncher").build()
        assertEquals(TaskOutcome.UP_TO_DATE, targetChanged.task(":buildWindowsLauncher")?.outcome)
    }

    private fun writeFixture() {
        Files.createDirectories(projectDirectory.resolve("jars"))
        Files.writeString(projectDirectory.resolve("settings.gradle.kts"), """
            rootProject.name = "packaging-incrementality-fixture"
        """.trimIndent())
        Files.writeString(projectDirectory.resolve("build.gradle.kts"), """
            val runtimeFiles = files(fileTree("jars") { include("*.jar") })
            val expectedJarNames = runtimeFiles.elements.map { locations ->
                locations.map { it.asFile.name }.sorted()
            }
            val expectedJarsFile = layout.buildDirectory.file("expected-jars.txt").get().asFile
            val writeExpectedJars = tasks.register("writeExpectedDistributionJars") {
                inputs.property("jarNames", expectedJarNames)
                outputs.file(expectedJarsFile)
                doLast {
                    expectedJarsFile.parentFile.mkdirs()
                    expectedJarsFile.writeText(expectedJarNames.get().joinToString("\n") + "\n")
                }
            }
            tasks.register<Zip>("platformZip") {
                dependsOn(writeExpectedJars)
                from(runtimeFiles)
                archiveFileName.set("dist.zip")
                destinationDirectory.set(layout.buildDirectory.dir("dist"))
            }
            tasks.register("buildWindowsLauncher") {
                inputs.files(
                    fileTree("rust-launcher") {
                        exclude("target/**")
                    },
                )
                outputs.file(file("rust-launcher/target/release/jGnash.exe"))
                doLast {
                    val rendered = fileTree("rust-launcher") {
                        exclude("target/**")
                    }.files.sortedBy { it.relativeTo(projectDir).path }.joinToString("\n") { file ->
                        file.relativeTo(projectDir).path + ":" + file.readText()
                    }
                    val binary = file("rust-launcher/target/release/jGnash.exe")
                    binary.parentFile.mkdirs()
                    binary.writeText(rendered)
                }
            }
        """.trimIndent())
    }

    private fun writeJar(name: String, contents: String) {
        val path = projectDirectory.resolve("jars/$name")
        Files.newOutputStream(path).use { output ->
            java.util.zip.ZipOutputStream(output).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("payload.txt"))
                zip.write(contents.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private fun writeText(relative: String, contents: String) {
        val path = projectDirectory.resolve(relative)
        Files.createDirectories(path.parent)
        Files.writeString(path, contents)
    }

    private fun readText(relative: String): String =
        Files.readString(projectDirectory.resolve(relative))

    private fun zipEntries(relative: String): List<String> =
        ZipFile(projectDirectory.resolve(relative).toFile()).use { zip ->
            zip.entries().asSequence().map { it.name }.toList()
        }

    private fun runner(vararg arguments: String): GradleRunner = GradleRunner.create()
        .withProjectDir(projectDirectory.toFile())
        .withArguments(*arguments, "--stacktrace", "--warning-mode=fail")
}
