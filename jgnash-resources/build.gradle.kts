plugins {
    id("jgnash.java-conventions")
}

description = "jGnash Resources"

val moduleName = "jgnash.resources"

tasks.processResources {
    val applicationVersion = project.version.toString()
    inputs.property("applicationVersion", applicationVersion)
    filesMatching(listOf("jgnash/resource/constants.properties", "jgnash/resource/html/en/notice.html")) {
        expand("version" to applicationVersion)
    }
}

tasks.jar {
    manifest.attributes["Automatic-Module-Name"] = moduleName
}


