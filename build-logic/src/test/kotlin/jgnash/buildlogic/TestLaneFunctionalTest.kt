package jgnash.buildlogic

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

class TestLaneFunctionalTest {
    @TempDir
    lateinit var projectDirectory: Path

    @Test
    fun `check runs each lane once with separate reports`() {
        writeFixture(
            """
            jgnashTestLanes {
                integrationTest("IntegrationTest")
                migrationTest("MigrationTest")
                uiTest("UiTest")
                compatibilityTest("CompatibilityTest")
            }
            """.trimIndent()
        )

        val result = runner("check").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":integrationTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":migrationTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":uiTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":compatibilityTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":verifyTestLaneSelection")?.outcome)

        assertEquals(1, testCount("test", "FastTest"))
        assertEquals(1, testCount("integrationTest", "IntegrationTest"))
        assertEquals(2, testCount("migrationTest", "MigrationTest"))
        assertEquals(1, testCount("uiTest", "UiTest"))
        assertEquals(1, testCount("compatibilityTest", "CompatibilityTest"))
        assertEquals(0, matchingTests("test", "IntegrationTest"))
        assertTrue(Files.isDirectory(projectDirectory.resolve("build/reports/tests/integrationTest")))
        assertTrue(Files.isDirectory(projectDirectory.resolve("build/reports/tests/migrationTest")))
        assertTrue(Files.isDirectory(projectDirectory.resolve("build/reports/tests/uiTest")))
        assertTrue(Files.isDirectory(projectDirectory.resolve("build/reports/tests/compatibilityTest")))
    }

    @Test
    fun `directly invoked lane rejects assignments that match no compiled test class`() {
        writeFixture(
            """
            jgnashTestLanes {
                integrationTest("MissingTest")
            }
            """.trimIndent()
        )

        val result = runner("integrationTest").buildAndFail()

        assertTrue(result.output.contains("do not match compiled test classes"), result.output)
        assertTrue(result.output.contains("MissingTest"), result.output)
    }

    @Test
    fun `module report includes a different project's UI lane`() {
        writeFixture("")
        Files.writeString(projectDirectory.resolve("settings.gradle.kts"), """
            rootProject.name = "lane-fixture"
            include("core", "ui-fixture")
        """.trimIndent())
        val coreSources = Files.createDirectories(projectDirectory.resolve("core/src/main/java/example"))
        Files.writeString(coreSources.resolve("SharedService.java"), """
            package example;

            public class SharedService {
                public static int value() {
                    return 42;
                }
            }
        """.trimIndent())
        Files.writeString(projectDirectory.resolve("core/build.gradle.kts"), """
            plugins { id("jgnash.java-conventions") }
            repositories { mavenCentral() }
        """.trimIndent())
        val uiSources = Files.createDirectories(projectDirectory.resolve("ui-fixture/src/test/java"))
        Files.writeString(uiSources.resolve("CoverageTest.java"), """
            import example.SharedService;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;

            class CoverageTest {
                @Test
                void coversSharedCode() {
                    assertEquals(42, SharedService.value());
                }
            }
        """.trimIndent())
        Files.writeString(projectDirectory.resolve("ui-fixture/build.gradle.kts"), """
            plugins { id("jgnash.java-conventions") }
            repositories { mavenCentral() }
            dependencies { testImplementation(project(":core")) }
            jgnashTestLanes { uiTest("CoverageTest") }
        """.trimIndent())

        val result = runner(":core:jacocoTestReport", "-PjgnashTestProgress").build()
        assertEquals(TaskOutcome.SUCCESS, result.task(":ui-fixture:uiTest")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":core:jacocoTestReport")?.outcome)
        assertTrue(result.output.contains("coversSharedCode() STARTED"), result.output)
        assertTrue(Files.exists(projectDirectory.resolve("ui-fixture/build/jacoco/uiTest.exec")))

        val report = projectDirectory.resolve("core/build/reports/jacoco/jacoco.xml")
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        val counters = factory.newDocumentBuilder().parse(report.toFile()).documentElement
            .getElementsByTagName("counter")
        assertTrue((0 until counters.length).any { index ->
            val attributes = counters.item(index).attributes
            attributes.getNamedItem("type").nodeValue == "LINE" &&
                attributes.getNamedItem("covered").nodeValue.toInt() > 0
        }, "The core report must include coverage from ui-fixture:uiTest")
    }

    private fun writeFixture(lanes: String) {
        Files.writeString(projectDirectory.resolve("settings.gradle.kts"), "rootProject.name = \"lane-fixture\"\n")
        Files.createDirectories(projectDirectory.resolve("gradle"))
        Files.writeString(
            projectDirectory.resolve("gradle/libs.versions.toml"),
            """
            [versions]
            junit = "5.14.4"

            [libraries]
            junit-bom = { module = "org.junit:junit-bom", version.ref = "junit" }
            junit-jupiter-api = { module = "org.junit.jupiter:junit-jupiter-api" }
            junit-jupiter-params = { module = "org.junit.jupiter:junit-jupiter-params" }
            junit-jupiter-engine = { module = "org.junit.jupiter:junit-jupiter-engine" }
            junit-platform-launcher = { module = "org.junit.platform:junit-platform-launcher" }
            awaitility = { module = "org.awaitility:awaitility", version = "4.3.0" }
            """.trimIndent()
        )
        Files.writeString(
            projectDirectory.resolve("build.gradle.kts"),
            """
            plugins {
                id("jgnash.java-conventions")
            }

            repositories {
                mavenCentral()
            }

            $lanes
            """.trimIndent()
        )
        val sources = Files.createDirectories(projectDirectory.resolve("src/test/java"))
        Files.writeString(
            sources.resolve("FastTest.java"),
            """
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            class FastTest {
                @Test
                void fast() {
                    assertTrue(true);
                }
            }
            """.trimIndent()
        )
        Files.writeString(
            sources.resolve("IntegrationTest.java"),
            """
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            class IntegrationTest {
                @Test
                void integration() {
                    assertTrue(true);
                }
            }
            """.trimIndent()
        )
        Files.writeString(
            sources.resolve("MigrationTest.java"),
            """
            import org.junit.jupiter.params.ParameterizedTest;
            import org.junit.jupiter.params.provider.ValueSource;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            class MigrationTest {
                @ParameterizedTest
                @ValueSource(strings = {"first", "second"})
                void migration(String value) {
                    assertTrue(!value.isEmpty());
                }
            }
            """.trimIndent()
        )
        Files.writeString(
            sources.resolve("UiTest.java"),
            """
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            class UiTest {
                @Test
                void ui() {
                    assertTrue(true);
                }
            }
            """.trimIndent()
        )
        Files.writeString(
            sources.resolve("CompatibilityTest.java"),
            """
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            class CompatibilityTest {
                @Test
                void compatibility() {
                    assertTrue(true);
                }
            }
            """.trimIndent()
        )
    }

    private fun testCount(lane: String, className: String): Int {
        val report = projectDirectory.resolve("build/test-results/$lane/TEST-$className.xml")
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(report.toFile())
            .documentElement.getAttribute("tests").toInt()
    }

    private fun matchingTests(lane: String, className: String): Int {
        val report = projectDirectory.resolve("build/test-results/$lane/TEST-$className.xml")
        return if (Files.exists(report)) testCount(lane, className) else 0
    }

    private fun runner(vararg arguments: String): GradleRunner = GradleRunner.create()
        .withProjectDir(projectDirectory.toFile())
        .withArguments(*arguments, "--stacktrace", "--warning-mode=fail")
        .withPluginClasspath()
}
