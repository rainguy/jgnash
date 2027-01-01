import edu.sc.seis.macAppBundle.MacAppBundlePluginExtension
import jgnash.buildlogic.JpackageToolchain
import jgnash.buildlogic.NativePlatform
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.bundling.Zip
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.application.tasks.CreateStartScripts
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService

description = "jGnash"

plugins {
    id("jgnash.java-conventions")
    application // creates a task to run the full application
    `java-library`
    alias(libs.plugins.javafx)
    alias(libs.plugins.mac.app.bundle) apply false
}

val legacyMacPackagingRequested = gradle.startParameter.taskNames.any {
    it.substringAfterLast(':') in setOf("createApp", "macDist", "macDistZip")
}

val jGnashVersion : String = version.toString()
val macAppDirectory = layout.buildDirectory.dir("macApp")

// Resolve every supported native variant during dependency maintenance and CI,
// independently of the host selected by the JavaFX plugin.
val javafxVerificationConfigurations = listOf("linux", "win", "mac-aarch64").associateWith { platform ->
    configurations.create("javafxVerification${platform.replace("-", "_")}") {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false // All seven modules are requested explicitly below.
    }
}

application {
    mainClass.set("jgnash.app.jGnash")
}

dependencies {
    for (library in listOf(libs.javafx.base, libs.javafx.fxml, libs.javafx.controls,
            libs.javafx.graphics, libs.javafx.media, libs.javafx.swing, libs.javafx.web)) {
        for ((platform, configuration) in javafxVerificationConfigurations) {
            add(configuration.name, variantOf(library) { classifier(platform) })
        }
    }

    implementation(project(":jgnash-resources"))
    implementation(project(":jgnash-core"))
    implementation(project(":jgnash-convert"))
    implementation(project(":jgnash-report-core"))
    implementation(project(":jgnash-plugin"))

    implementation(libs.picocli)

    implementation(libs.commons.lang)
    implementation(libs.commons.math)

    // Include the supported JavaFX platforms in the classpath.
    // The platform specific libraries are excluded when the distribution is assembled
    implementation(libs.bundles.javafx)

    runtimeOnly(variantOf(libs.javafx.base) { classifier("linux") })
    runtimeOnly(variantOf(libs.javafx.fxml) { classifier("linux") })
    runtimeOnly(variantOf(libs.javafx.controls) { classifier("linux") })
    runtimeOnly(variantOf(libs.javafx.graphics) { classifier("linux") })
    runtimeOnly(variantOf(libs.javafx.media) { classifier("linux") })
    runtimeOnly(variantOf(libs.javafx.swing) { classifier("linux") })
    runtimeOnly(variantOf(libs.javafx.web) { classifier("linux") })

    runtimeOnly(variantOf(libs.javafx.base) { classifier("win") })
    runtimeOnly(variantOf(libs.javafx.fxml) { classifier("win") })
    runtimeOnly(variantOf(libs.javafx.controls) { classifier("win") })
    runtimeOnly(variantOf(libs.javafx.graphics) { classifier("win") })
    runtimeOnly(variantOf(libs.javafx.media) { classifier("win") })
    runtimeOnly(variantOf(libs.javafx.swing) { classifier("win") })
    runtimeOnly(variantOf(libs.javafx.web) { classifier("win") })

    runtimeOnly(variantOf(libs.javafx.base) { classifier("mac-aarch64") })
    runtimeOnly(variantOf(libs.javafx.fxml) { classifier("mac-aarch64") })
    runtimeOnly(variantOf(libs.javafx.controls) { classifier("mac-aarch64") })
    runtimeOnly(variantOf(libs.javafx.graphics) { classifier("mac-aarch64") })
    runtimeOnly(variantOf(libs.javafx.media) { classifier("mac-aarch64") })
    runtimeOnly(variantOf(libs.javafx.swing) { classifier("mac-aarch64") })
    runtimeOnly(variantOf(libs.javafx.web) { classifier("mac-aarch64") })
    // end hack

    // required of Unit testing JavaFX
    testImplementation(libs.testfx.junit5)
    testImplementation(libs.testfx.monocle)

    // TestFX pulls assertj-core 3.13.2, which has an XXE advisory in isXmlEqualTo;
    // constrain test classpaths to the patched release.
    constraints {
        testImplementation(libs.assertj.core)
        testRuntimeOnly(libs.assertj.core)
    }
}

javafx {
    version = libs.versions.javafx.get()
    modules("javafx.base", "javafx.controls", "javafx.fxml", "javafx.web", "javafx.swing",
            "javafx.graphics", "javafx.media")
}


jgnashTestLanes {
    uiTest("jgnash.uifx.control.autocomplete.AutoCompleteModelTest")
}

// Unsigned native application images for the supported packaging hosts in ADR 0008.
// jpackage can only build for the host that runs it, so build and verify these tasks
// natively on Linux x64, Windows x64, and macOS Apple Silicon.
val nativePlatform = NativePlatform.detect(System.getProperty("os.name"), System.getProperty("os.arch"))

fun monocleJar(): File {
    val jar = configurations.getByName("testRuntimeClasspath").files
        .firstOrNull { it.name.startsWith("openjfx-monocle-") && it.name.endsWith(".jar") }
    if (jar == null) {
        throw GradleException("TestFX Monocle JAR is unavailable; run the dependency resolution tasks")
    }
    return jar
}

if (nativePlatform == null) {
    val unsupportedMessage = NativePlatform.unsupportedMessage(
        System.getProperty("os.name"),
        System.getProperty("os.arch"),
    )
    tasks.register("packageNativeImage") {
        group = "distribution"
        description = "Builds the unsigned native application image for the current host"
        doLast { throw GradleException(unsupportedMessage) }
    }
    tasks.register("verifyNativeImage") {
        group = "verification"
        description = "Verifies the packaged native image for the current host"
        doLast { throw GradleException(unsupportedMessage) }
    }
} else {
    val java21Launcher = extensions.getByType(JavaToolchainService::class.java).launcherFor {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    val nativeImageRoot = layout.buildDirectory.dir("native-image").get().asFile
    val nativeImageInput = nativeImageRoot.resolve("input")
    val nativeImageOutput = nativeImageRoot.resolve("output")
    val nativeImageDirectory = nativeImageOutput.resolve(nativePlatform.imageDirectoryName)
    val nativeImageReport = layout.buildDirectory.file(
        "reports/native-image/${nativePlatform.id}.json",
    ).get().asFile
    // Resolve the Java 21 toolchain only when packaging or verification needs it,
    // so unrelated tasks can still report verifyJava21Toolchain guidance.
    val java21Home = java21Launcher.map { it.metadata.installationPath.asFile }
    val jpackageToolchain = java21Home.map { home ->
        JpackageToolchain.identity(home, nativePlatform.jpackageExecutable)
    }

    val stageNativeImageInput = tasks.register<Sync>("stageNativeImageInput") {
        group = "distribution"
        description = "Stages host-only application and dependency JARs for jpackage"
        into(nativeImageInput)
        from(configurations.runtimeClasspath) {
            eachFile {
                if (nativePlatform.isForeignJavaFxJar(name)) {
                    exclude()
                }
            }
        }
        from(tasks.named("jar"))
        duplicatesStrategy = DuplicatesStrategy.FAIL
    }

    val jpackageNativeImage = tasks.register("jpackageNativeImage") {
        group = "distribution"
        description = "Builds the unsigned native jGnash image with jpackage for ${nativePlatform.id}"
        dependsOn(stageNativeImageInput)
        val iconFile = rootProject.file(nativePlatform.icon)
        inputs.dir(nativeImageInput)
        inputs.file(iconFile)
        inputs.property("nativePlatform", nativePlatform.id)
        inputs.property("applicationVersion", jGnashVersion)
        inputs.property("jpackageToolchain", jpackageToolchain)
        inputs.dir(java21Home.map { it.resolve("jmods") })
            .withPropertyName("jpackageJmods")
        outputs.dir(nativeImageDirectory)
        doFirst {
            nativeImageDirectory.deleteRecursively()
        }
        doLast {
            val javaHome = java21Home.get()
            val jpackage = javaHome.resolve(nativePlatform.jpackageExecutable)
            if (!jpackage.isFile) {
                throw GradleException("jpackage was not found in the Java 21 toolchain: $jpackage")
            }
            nativeImageOutput.mkdirs()
            val jpackageOutput = providers.exec {
                workingDir = projectDir
                commandLine(
                    jpackage.absolutePath,
                    "--type", "app-image",
                    "--name", "jGnash",
                    "--app-version", jGnashVersion,
                    "--vendor", "jGnash",
                    "--description", "jGnash personal finance application",
                    "--input", nativeImageInput.absolutePath,
                    "--main-jar", "jgnash-fx-$jGnashVersion.jar",
                    "--main-class", "jgnash.app.jGnash",
                    "--dest", nativeImageOutput.absolutePath,
                    "--icon", iconFile.absolutePath,
                )
            }
            val result = jpackageOutput.result.get()
            val stdout = jpackageOutput.standardOutput.asText.get()
            val stderr = jpackageOutput.standardError.asText.get()
            if (result.exitValue != 0) {
                throw GradleException(
                    "jpackage failed with exit code ${result.exitValue}:\n$stdout\n$stderr",
                )
            }
            logger.info(stdout)
            logger.info(stderr)
            check(nativeImageDirectory.isDirectory) {
                "jpackage did not produce the expected image directory $nativeImageDirectory"
            }
        }
    }

    val copyNativeImageDocs = tasks.register<Copy>("copyNativeImageDocs") {
        group = "distribution"
        description = "Adds license and documentation files to the native image"
        dependsOn(jpackageNativeImage)
        from(rootProject.file("COPYING"))
        from(rootProject.file("README.adoc"))
        from(rootProject.file("README.html"))
        from(rootProject.file("changelog.adoc"))
        from(rootProject.file("jgnash-manual/src/Manual.pdf"))
        into(nativeImageDirectory.resolve(nativePlatform.docsDirectory))
    }

    val mt940Project = rootProject.project(":mt940")
    val copyNativeImagePlugin = tasks.register<Copy>("copyNativeImagePlugin") {
        group = "distribution"
        description = "Adds the shipped mt940 plugin to the native image"
        dependsOn(jpackageNativeImage, ":mt940:jar")
        from(mt940Project.layout.buildDirectory.dir("libs")) {
            include("mt940-$jGnashVersion.jar")
        }
        into(nativeImageDirectory.resolve(nativePlatform.pluginDirectory))
    }

    tasks.register("packageNativeImage") {
        group = "distribution"
        description = "Builds the unsigned native jGnash application image for ${nativePlatform.id}"
        dependsOn(jpackageNativeImage, copyNativeImageDocs, copyNativeImagePlugin)
    }

    tasks.register<Exec>("verifyNativeImage") {
        group = "verification"
        description = "Verifies the native image layout, payload, and launcher startup for ${nativePlatform.id}"
        dependsOn("packageNativeImage", rootProject.tasks.named("testNativeImageVerifier"))
        val pythonCommand = if (nativePlatform.isWindows) "python" else "python3"
        val script = rootProject.file("gradle/verify-native-image.py")
        inputs.file(script)
        doFirst {
            commandLine(
                pythonCommand,
                script.absolutePath,
                "--image", nativeImageDirectory.absolutePath,
                "--target", nativePlatform.id,
                "--version", jGnashVersion,
                "--javafx-version", libs.versions.javafx.get(),
                "--launcher", nativePlatform.launcher,
                "--app-jars", nativePlatform.appJarsDirectory,
                "--plugin-dir", nativePlatform.pluginDirectory,
                "--plugin-jar", "mt940-$jGnashVersion.jar",
                "--docs-dir", nativePlatform.docsDirectory,
                "--runtime-dir", nativePlatform.runtimeDirectory,
                "--runtime-home", nativePlatform.runtimeHomeDirectory,
                "--fx-classifier", nativePlatform.fxClassifier,
                "--glass-entry", nativePlatform.glassLibraryEntry,
                "--java-home", java21Home.get().absolutePath,
                "--monocle-jar", monocleJar().absolutePath,
                "--report", nativeImageReport.absolutePath,
            )
        }
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("jgnash.test.javafx.version", libs.versions.javafx.get())
}

// Transitional per-platform distributions. Each ZIP bundles the supported
// platform's JavaFX classifier JARs so the application never downloads
// executable dependencies at runtime. Native application images remain the
// long-term packaged target; these platform ZIPs are the transitional format
// until the packaged-runtime cutover is complete.
val distributionDirectory = providers.gradleProperty("jgnash.distDir")
    .map { rootProject.file(it) }
    .orElse(rootDir)
val applicationJar = tasks.named("jar")
val runtimeClasspathFiles = configurations.runtimeClasspath.get()
val windowsHost = nativePlatform?.isWindows == true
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
        outputs.file(rootProject.file("rust-launcher/target/release/jGnash.exe"))
        doFirst {
            val binary = rootProject.file("rust-launcher/target/release/jGnash.exe")
            if (binary.exists()) {
                binary.delete()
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
    val distributionRoot = "jGnash-$jGnashVersion-${platform.id}"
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
            from("../changelog.adoc")
            from("../README.html")
            from("../README.adoc")
            from("scripts") {
                into("scripts")
            }
            if (platform.isWindows) {
                if (windowsHost) {
                    dependsOn(buildWindowsLauncher!!)
                    from(rootProject.file("rust-launcher/target/release/jGnash.exe")) {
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
            from("../mt940/build/libs") {
                include("mt940-$jGnashVersion.jar")
                into("plugins")
            }
        }
    }

    platform.id to tasks.register<Zip>("distZip$platformName") {
        group = "distribution"
        description = "Builds the ${platform.id} distribution ZIP"
        dependsOn(stageDistribution)
        from(stageDirectory)
        archiveFileName.set("jgnash-$jGnashVersion-${platform.id}-bin.zip")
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

// Keep this compatibility graph visible to locking even when packaging is not
// requested. macAppBundle reads the removed Java plugin "runtime" configuration.
configurations.create("runtime") {
    val source = configurations.runtimeClasspath.get()
    extendsFrom(source)
    isCanBeConsumed = false
    isCanBeResolved = true
    // Configuration inheritance covers dependencies, but not variant attributes.
    fun <T : Any> copyAttribute(key: Attribute<T>) {
        source.attributes.getAttribute(key)?.let { attributes.attribute(key, it) }
    }
    source.attributes.keySet().forEach { copyAttribute(it) }
}

if (legacyMacPackagingRequested) {
    apply(plugin = "edu.sc.seis.macAppBundle")

    configure<MacAppBundlePluginExtension> {
        appStyle = "universalJavaApplicationStub"
        appName = "jGnash-$jGnashVersion"
        mainClassName = "jgnash.app.jGnash"
        icon = "../deployfx/gnome-money.icns"
        javaProperties["apple.laf.useScreenMenuBar"] = "true"
    }
}

tasks.jar {
    // Keep jar clean:
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.MF")

    manifest {
        attributes(mapOf("Main-Class" to "jgnash.app.jGnash"))
    }
}

tasks.register("macDist") {
    description = "Creates a Mac compatible .app distribution directory"
    dependsOn("createApp", "distZip")

    doLast {
        configurations.runtimeClasspath.get().files.forEach {
            // copy all files in the class path, but ignore windows and linux specific files
            if (!it.name.contains("linux.jar") && !it.name.contains("win.jar")) {
                val javaDirectory = macAppDirectory.get()
                    .dir("jGnash-$jGnashVersion.app/Contents/Java")
                    .asFile
                it.copyTo(javaDirectory.resolve(it.name), true)
            }
        }
    }
}

tasks.register<Zip>("macDistZip") {
    description = "Creates a Mac compatible archive of the .app distribution directory"

    dependsOn("clean", "macDist")
    archiveFileName.set("jGnash-$jGnashVersion.App.zip")
    destinationDirectory.set(rootDir)

    from(macAppDirectory)

    from("../jgnash-manual/src/Manual.pdf") {
        into("jGnash-$jGnashVersion.app/Contents/SharedSupport")
    }

    from("../changelog.adoc") {
        into("jGnash-$jGnashVersion.app/Contents/SharedSupport")
    }

    from("../README.adoc") {
        into("jGnash-$jGnashVersion.app/Contents/SharedSupport")
    }

    from("../README.html") {
        into("jGnash-$jGnashVersion.app/Contents/SharedSupport")
    }
}

if (nativePlatform == null) {
    tasks.register("verifyPlatformDistribution") {
        group = "verification"
        description = "Verifies the packaged distribution ZIP for the current host"
        doLast {
            throw GradleException(
                NativePlatform.unsupportedMessage(
                    System.getProperty("os.name"),
                    System.getProperty("os.arch"),
                ),
            )
        }
    }
} else {
    val distributionVerifier = rootProject.file("gradle/verify-distribution.py")
    val platformZip = platformDistributionTasks.getValue(nativePlatform.id)
    val distributionReport = layout.buildDirectory.file(
        "reports/native-image/${nativePlatform.id}-distribution.json",
    ).get().asFile
    val expectedJarsFile = layout.buildDirectory.file(
        "platform-distributions/${nativePlatform.id}-expected-jars.txt",
    ).get().asFile
    val hostRuntimeFiles = platformRuntimeFilesByPlatform.getValue(nativePlatform.id)
    val expectedJarNames = hostRuntimeFiles.elements.map { locations ->
        locations.map { location -> location.asFile.name }.sorted()
    }
    val writeExpectedJars = tasks.register("writeExpectedDistributionJars") {
        group = "verification"
        description = "Writes the exact runtime JAR names expected in the ${nativePlatform.id} ZIP"
        dependsOn(applicationJar)
        inputs.property("jarNames", expectedJarNames)
        outputs.file(expectedJarsFile)
        doLast {
            expectedJarsFile.parentFile.mkdirs()
            val names = expectedJarNames.get()
            expectedJarsFile.writeText(names.joinToString("\n") + "\n")
        }
    }
    val java21Home = extensions.getByType(JavaToolchainService::class.java).launcherFor {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    tasks.register<Exec>("verifyPlatformDistribution") {
        group = "verification"
        description = "Verifies the ${nativePlatform.id} distribution ZIP starts offline"
        dependsOn(platformZip, writeExpectedJars, rootProject.tasks.named("testNativeImageVerifier"))
        val pythonCommand = if (nativePlatform.isWindows) "python" else "python3"
        inputs.file(distributionVerifier)
        inputs.file(expectedJarsFile)
        doFirst {
            val command = mutableListOf(
                pythonCommand,
                distributionVerifier.absolutePath,
                "--archive", platformZip.get().archiveFile.get().asFile.absolutePath,
                "--target", nativePlatform.id,
                "--version", jGnashVersion,
                "--javafx-version", libs.versions.javafx.get(),
                "--fx-classifier", nativePlatform.fxClassifier,
                "--java-home", java21Home.get().metadata.installationPath.asFile.absolutePath,
                "--expected-jars-file", expectedJarsFile.absolutePath,
                "--monocle-jar", monocleJar().absolutePath,
                "--report", distributionReport.absolutePath,
            )
            if (nativePlatform.isWindows) {
                command += listOf(
                    "--launcher-source",
                    rootProject.file("rust-launcher/target/release/jGnash.exe").absolutePath,
                )
            }
            commandLine(command)
        }
    }
}

// The hosted native-image matrix runs `:jgnash-fx:verifyNativeImage` on every
// supported host. Keep the per-platform distribution offline check coupled to
// that entry point so both packaged formats are verified on all three targets.
tasks.named("verifyNativeImage") {
    finalizedBy("verifyPlatformDistribution")
}
