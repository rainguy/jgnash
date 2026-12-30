package jgnash.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.javadoc.Javadoc
import org.gradle.api.tasks.testing.Test
import org.gradle.external.javadoc.StandardJavadocDocletOptions
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import java.io.File

class JgnashJavaConventionsPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        with(project) {
            pluginManager.apply("java")
            pluginManager.apply("jacoco")

            group = "jgnash"
            version = "3.7.6"

            val javaVersion = JavaLanguageVersion.of(21)
            extensions.getByType(JavaPluginExtension::class.java).toolchain.languageVersion.set(javaVersion)

            val java21Launcher = extensions.getByType(JavaToolchainService::class.java).launcherFor {
                languageVersion.set(javaVersion)
            }

            val verifyJava21Toolchain = if (project == rootProject) {
                tasks.register("verifyJava21Toolchain") {
                    group = "verification"
                    description = "Verifies that a Java 21 JDK toolchain is available"

                    doLast {
                        try {
                            java21Launcher.get()
                        } catch (exception: Exception) {
                            throw GradleException(
                                "A Java 21 JDK toolchain is required. Install JDK 21 or configure " +
                                    "org.gradle.java.installations.paths before running the build.",
                                exception
                            )
                        }
                    }
                }
            } else {
                rootProject.tasks.named("verifyJava21Toolchain")
            }

            tasks.withType(JavaCompile::class.java).configureEach {
                dependsOn(verifyJava21Toolchain)
                options.release.set(21)
                options.encoding = "UTF-8"
            }

            tasks.withType(Javadoc::class.java).configureEach {
                dependsOn(verifyJava21Toolchain)
                (options as StandardJavadocDocletOptions).apply {
                    encoding = "UTF-8"
                    charSet = "UTF-8"
                    docEncoding = "UTF-8"
                }
            }

            val logTestProgress = providers.gradleProperty("jgnashTestProgress").isPresent
            tasks.withType(Test::class.java).configureEach {
                dependsOn(verifyJava21Toolchain)
                javaLauncher.set(java21Launcher)
                useJUnitPlatform()
                testLogging {
                    if (logTestProgress) {
                        events("STARTED", "PASSED", "FAILED", "SKIPPED")
                    } else {
                        events("FAILED", "SKIPPED")
                    }
                    showStandardStreams = false
                }
                val taskName = name
                extensions.configure(JacocoTaskExtension::class.java) {
                    setDestinationFile(project.layout.buildDirectory.file("jacoco/$taskName.exec").get().asFile)
                }
            }

            tasks.withType(AbstractArchiveTask::class.java).configureEach {
                isPreserveFileTimestamps = false
                isReproducibleFileOrder = true
            }

            tasks.withType(Jar::class.java).configureEach {
                manifest.attributes(
                    mapOf(
                        "Implementation-Title" to provider { project.description ?: project.name },
                        "Implementation-Version" to provider { project.version.toString() },
                        "Implementation-Vendor" to "jGnash"
                    )
                )
            }

            val slowLanes = listOf("integrationTest", "migrationTest", "uiTest", "compatibilityTest")
            val testLanes = extensions.create("jgnashTestLanes", JgnashTestLanesExtension::class.java)
            val testSourceSet = extensions.getByType(SourceSetContainer::class.java).getByName("test")
            val testTask = tasks.named("test", Test::class.java)
            val laneTasks = slowLanes.associateWith { lane ->
                tasks.register(lane, Test::class.java).apply {
                    configure {
                        group = "verification"
                        description = "Runs the $lane test lane"
                        testClassesDirs = testSourceSet.output.classesDirs
                        classpath = testSourceSet.runtimeClasspath
                        reports.junitXml.outputLocation.set(layout.buildDirectory.dir("test-results/$lane"))
                        reports.html.outputLocation.set(layout.buildDirectory.dir("reports/tests/$lane"))
                        binaryResultsDirectory.set(layout.buildDirectory.dir("test-results/$lane/binary"))
                    }
                }
            }
            val verifyTestLaneSelection = tasks.register("verifyTestLaneSelection") {
                group = "verification"
                description = "Verifies that all test classes are assigned to exactly one test lane"
                dependsOn(tasks.named("testClasses"))
                notCompatibleWithConfigurationCache("Inspects compiled test classes at execution time")
            }

            afterEvaluate {
                val assignments = testLanes.snapshot()
                val duplicates = assignments
                    .flatMap { (lane, classes) -> classes.map { it to lane } }
                    .groupBy({ it.first }, { it.second })
                    .filterValues { it.size > 1 }
                if (duplicates.isNotEmpty()) {
                    throw GradleException("Test classes assigned to multiple lanes: $duplicates")
                }

                val pattern = { className: String -> className.replace('.', '/') + ".class" }
                assignments.forEach { (lane, classes) ->
                    val task = laneTasks.getValue(lane).get()
                    task.dependsOn(verifyTestLaneSelection)
                    if (classes.isEmpty()) {
                        task.enabled = false
                    } else {
                        task.include(*classes.map(pattern).toTypedArray())
                    }
                }

                val slowClasses = assignments.values.flatten()
                testTask.configure {
                    dependsOn(verifyTestLaneSelection)
                    if (slowClasses.isNotEmpty()) {
                        exclude(*slowClasses.map(pattern).toTypedArray())
                    }
                }

                val classDirectories = testSourceSet.output.classesDirs.files
                verifyTestLaneSelection.configure {
                    inputs.files(classDirectories)
                    doLast {
                        val presentClasses = classDirectories
                            .filter { it.isDirectory }
                            .flatMap { directory ->
                                directory.walkTopDown()
                                    .filter { it.isFile && it.extension == "class" }
                                    .map { file ->
                                        directory.toPath().relativize(file.toPath()).toString()
                                            .replace(File.separatorChar, '/')
                                    }
                                    .toList()
                            }
                            .toSet()
                        val missing = assignments.flatMap { (lane, classes) ->
                            classes.map { lane to pattern(it) }
                        }.filter { (_, classFile) -> classFile !in presentClasses }
                        if (missing.isNotEmpty()) {
                            throw GradleException(
                                "Test lane assignments do not match compiled test classes: $missing"
                            )
                        }
                        logger.lifecycle(
                            "Verified ${presentClasses.size} compiled test class files and " +
                                "${slowClasses.size} slow-lane assignments for ${project.path}."
                        )
                    }
                }
            }

            tasks.named("check") {
                dependsOn(laneTasks.values)
                dependsOn(verifyTestLaneSelection)
            }

            // A test can exercise classes from any module on its runtime classpath.
            // JaCoCo matches recorded probes to the classes in each module's report.
            val coverageLanes = listOf("test") + slowLanes
            val coverageProjects = providers.provider {
                rootProject.allprojects.filter { it.plugins.hasPlugin(JgnashJavaConventionsPlugin::class.java) }
            }
            val coverageTests = coverageProjects.map { projects ->
                projects.flatMap { testedProject ->
                    coverageLanes.map { lane -> testedProject.tasks.named(lane, Test::class.java) }
                }
            }
            val isProductionModule = project != rootProject && project.file("src/main/java").isDirectory
            tasks.named("jacocoTestReport", JacocoReport::class.java).configure {
                group = "verification"
                description = "Generates merged JaCoCo HTML, XML, and CSV reports from all test lanes"
                when {
                    project == rootProject -> {
                        enabled = false
                        dependsOn(coverageProjects.map { projects ->
                            projects.filter { it != rootProject }.map { it.tasks.named("jacocoTestReport") }
                        })
                    }
                    !isProductionModule -> enabled = false
                    else -> {
                        dependsOn(coverageTests)
                        executionData.setFrom(coverageTests.map { tests ->
                            tests.mapNotNull { test ->
                                val task = test.get()
                                val jacoco = task.extensions.getByType(JacocoTaskExtension::class.java)
                                jacoco.destinationFile.takeIf { task.enabled && jacoco.isEnabled }
                            }
                        })
                        val mainSourceSet = project.extensions.getByType(SourceSetContainer::class.java).getByName("main")
                        classDirectories.setFrom(mainSourceSet.output.classesDirs)
                        sourceDirectories.setFrom(mainSourceSet.allJava.srcDirs)
                        reports {
                            html.required.set(true)
                            html.outputLocation.set(project.layout.buildDirectory.dir("reports/jacoco/html"))
                            xml.required.set(true)
                            xml.outputLocation.set(project.layout.buildDirectory.file("reports/jacoco/jacoco.xml"))
                            csv.required.set(true)
                            csv.outputLocation.set(project.layout.buildDirectory.file("reports/jacoco/jacoco.csv"))
                        }
                    }
                }
            }

            val libraries = extensions.getByType(VersionCatalogsExtension::class.java).named("libs")
            dependencies.add(
                "testImplementation",
                dependencies.platform(libraries.findLibrary("junit-bom").get())
            )
            dependencies.add(
                "testImplementation",
                libraries.findLibrary("junit-jupiter-api").get()
            )
            dependencies.add(
                "testImplementation",
                libraries.findLibrary("junit-jupiter-params").get()
            )
            dependencies.add(
                "testRuntimeOnly",
                libraries.findLibrary("junit-jupiter-engine").get()
            )
            dependencies.add(
                "testRuntimeOnly",
                libraries.findLibrary("junit-platform-launcher").get()
            )
            dependencies.add("testImplementation", libraries.findLibrary("awaitility").get())
        }
    }
}
