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

val testNativeImageVerifier = tasks.register<Exec>("testNativeImageVerifier") {
    group = "verification"
    description = "Runs unit tests for the native image verifier"
    val pythonCommand = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        "python"
    } else {
        "python3"
    }
    environment("PYTHONDONTWRITEBYTECODE", "1")
    commandLine(pythonCommand, "-m", "unittest", "discover", "-s", "gradle/tests", "-v")
}

tasks.named("check") {
    dependsOn(gradle.includedBuild("build-logic").task(":test"))
    dependsOn(testNativeImageVerifier)
}
