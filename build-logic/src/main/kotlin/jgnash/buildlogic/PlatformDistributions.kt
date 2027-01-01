package jgnash.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Zip
import org.gradle.jvm.application.tasks.CreateStartScripts
import org.gradle.kotlin.dsl.register
import java.io.File

class PlatformDistributions(
    val archives: Map<String, TaskProvider<Zip>>,
    val expectedJars: ExpectedDistributionJars?,
)

class ExpectedDistributionJars(val task: TaskProvider<Task>, val file: File)

/**
 * Registers the production ZIP graph, including the manifest consumed by the
 * host smoke check. The native output path is an explicit input so TestKit can
 * use the same staging and Cargo tasks with a dependency-free host crate.
 */
fun Project.registerPlatformDistributions(
    host: NativePlatform?,
    version: String,
    runtimeClasspathFiles: FileCollection,
    windowsBinary: File = rootProject.file("rust-launcher/target/release/jGnash.exe"),
): PlatformDistributions {
    val distributionDirectory = providers.gradleProperty("jgnash.distDir")
        .map { rootProject.file(it) }
        .orElse(rootDir)
    val applicationJar = tasks.named("jar")
    val windowsHost = host?.isWindows == true
    val windowsLauncherOverride = providers.gradleProperty("jgnash.windowsLauncher")
        .map { rootProject.file(it) }
    val buildWindowsLauncher = if (windowsHost) {
        tasks.register<Exec>("buildWindowsLauncher") {
            group = "distribution"
            description = "Builds the Windows Rust launcher with the locked Cargo graph"
            workingDir = rootProject.file("rust-launcher")
            commandLine("cargo", "build", "--locked", "--release")
            inputs.files(
                rootProject.fileTree("rust-launcher") {
                    exclude("target/**")
                },
            )
            outputs.file(windowsBinary)
            doFirst {
                if (windowsBinary.exists()) {
                    windowsBinary.delete()
                }
            }
        }
    } else {
        null
    }
    val normalizedUnixLauncher = tasks.register("normalizeUnixLauncher") {
        group = "distribution"
        description = "Stages the Unix launcher with LF line endings"
        val source = rootProject.file("jGnash")
        val output = layout.buildDirectory.file("platform-launchers/jGnash")
        inputs.file(source)
        outputs.file(output)
        doLast {
            val text = source.readText(Charsets.UTF_8)
                .replace("\r\n", "\n")
                .replace('\r', '\n')
            val target = output.get().asFile
            target.parentFile.mkdirs()
            target.writeText(text, Charsets.UTF_8)
        }
    }
    val platformRuntimeFilesByPlatform = mutableMapOf<String, ConfigurableFileCollection>()
    val platformDistributionTasks = NativePlatform.supported.associate { platform ->
        val platformName = platform.id.split("-").joinToString("") { part ->
            part.replaceFirstChar { it.uppercase() }
        }
        val distributionRoot = "jGnash-$version-${platform.id}"
        val platformRuntimeFiles = files(
            runtimeClasspathFiles.filter { !platform.isForeignJavaFxJar(it.name) },
            applicationJar,
        )
        platformRuntimeFilesByPlatform[platform.id] = platformRuntimeFiles

        val startScriptsDirectory = layout.buildDirectory
            .dir("platform-scripts/${platform.id}").get().asFile
        val platformStartScripts = tasks.register<CreateStartScripts>("startScripts$platformName") {
            group = "distribution"
            description = "Generates start scripts for the ${platform.id} distribution"
            applicationName = "jgnash"
            mainClass.set("jgnash.app.jGnash")
            classpath = platformRuntimeFiles
            outputDir = startScriptsDirectory
            doLast {
                if (platform.isWindows) {
                    val script = startScriptsDirectory.resolve("jgnash.bat")
                    val text = script.readText()
                    val pattern = Regex("""(?m)^set CLASSPATH=.*$""")
                    check(pattern.containsMatchIn(text)) {
                        "jgnash.bat does not contain a CLASSPATH setting"
                    }
                    // cmd.exe rejects the fully expanded explicit classpath once the
                    // extraction path is long. The lib directory is validated to hold
                    // exactly the bundled jars, so use Java's wildcard classpath.
                    script.writeText(pattern.replace(text) { """set CLASSPATH=%APP_HOME%\lib\*""" })
                } else {
                    val script = startScriptsDirectory.resolve("jgnash")
                    val text = script.readText()
                    script.writeText(text.replace("\r\n", "\n").replace('\r', '\n'))
                }
            }
        }

        val stageDirectory = layout.buildDirectory.dir("platform-distributions/${platform.id}")
        val stageDistribution = tasks.register<Sync>("stageDistribution$platformName") {
            group = "distribution"
            description = "Stages the ${platform.id} distribution"
            dependsOn(platformStartScripts, ":mt940:jar")
            into(stageDirectory)
            duplicatesStrategy = DuplicatesStrategy.FAIL

            into(distributionRoot) {
                from(platformRuntimeFiles) {
                    into("lib")
                }
                from(platformStartScripts) {
                    into("bin")
                }
                from(rootProject.file("jgnash-manual/src/Manual.pdf"))
                from(rootProject.file("changelog.adoc"))
                from(rootProject.file("README.html"))
                from(rootProject.file("README.adoc"))
                from("scripts") {
                    into("scripts")
                }
                if (platform.isWindows) {
                    if (windowsHost) {
                        dependsOn(buildWindowsLauncher!!)
                        from(windowsBinary) {
                            rename { "jGnash.exe" }
                        }
                    } else if (windowsLauncherOverride.isPresent) {
                        val sourceLauncher = windowsLauncherOverride.get()
                        doFirst {
                            if (!sourceLauncher.isFile) {
                                throw GradleException(
                                    "The supplied -Pjgnash.windowsLauncher does not exist: $sourceLauncher",
                                )
                            }
                        }
                        from(sourceLauncher) {
                            rename { "jGnash.exe" }
                        }
                    } else {
                        doFirst {
                            throw GradleException(
                                "The Windows distribution requires a freshly built Rust launcher. " +
                                    "Build it on Windows or pass " +
                                    "-Pjgnash.windowsLauncher=<path to a freshly built jGnash.exe>.",
                            )
                        }
                    }
                } else {
                    from(normalizedUnixLauncher)
                }
                from(rootProject.project(":mt940").layout.buildDirectory.dir("libs")) {
                    include("mt940-$version.jar")
                    into("plugins")
                }
            }
        }

        platform.id to tasks.register<Zip>("distZip$platformName") {
            group = "distribution"
            description = "Builds the ${platform.id} distribution ZIP"
            dependsOn(stageDistribution)
            from(stageDirectory)
            archiveFileName.set("jgnash-$version-${platform.id}-bin.zip")
            destinationDirectory.fileProvider(distributionDirectory)
            eachFile {
                if (relativePath.pathString in setOf(
                        "$distributionRoot/jGnash",
                        "$distributionRoot/bin/jgnash",
                        "$distributionRoot/bin/jgnash.bat",
                    )) {
                    permissions {
                        unix("rwxr-xr-x")
                    }
                }
            }
        }
    }

    val distPlatformZips = tasks.register("distPlatformZips") {
        group = "distribution"
        description = "Builds the supported per-platform distribution ZIPs"
        platformDistributionTasks.forEach { (platformId, task) ->
            if (platformId != "windows-x64" || windowsHost || windowsLauncherOverride.isPresent) {
                dependsOn(task)
            }
        }
    }

    // The single cross-platform distribution is replaced by platform ZIPs so no
    // archive contains foreign JavaFX classifiers.
    tasks.named("distZip") {
        enabled = false
    }
    tasks.named("distTar") {
        enabled = false
    }
    tasks.named("assembleDist") {
        dependsOn(distPlatformZips)
    }

    val manifest = host?.let {
        val expectedJarsFile = layout.buildDirectory.file(
            "platform-distributions/${host.id}-expected-jars.txt",
        ).get().asFile
        val hostRuntimeFiles = platformRuntimeFilesByPlatform.getValue(host.id)
        val expectedJarNames = hostRuntimeFiles.elements.map { locations ->
            locations.map { location -> location.asFile.name }.sorted()
        }
        val writeExpectedJars = tasks.register("writeExpectedDistributionJars") {
            group = "verification"
            description = "Writes the exact runtime JAR names expected in the ${host.id} ZIP"
            dependsOn(hostRuntimeFiles)
            inputs.property("jarNames", expectedJarNames)
            outputs.file(expectedJarsFile)
            doLast {
                expectedJarsFile.parentFile.mkdirs()
                val names = expectedJarNames.get()
                expectedJarsFile.writeText(names.joinToString("\n") + "\n")
            }
        }
        ExpectedDistributionJars(writeExpectedJars, expectedJarsFile)
    }
    return PlatformDistributions(platformDistributionTasks, manifest)
}
