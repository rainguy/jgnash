description = "jGnash Report Core"

val moduleName = "jgnash.report"

plugins {
    id("jgnash.java-conventions")
    `java-library`
}

dependencies {
    implementation(project(":jgnash-resources"))
    implementation(project(":jgnash-core"))

    implementation(libs.apache.poi) {
        exclude(module = "stax-api")
        exclude(module = "xml-apis")
    }

    implementation(libs.pdfbox)
    implementation(libs.pdfbox.tools)
    implementation(libs.commons.lang)

    // PDFBox pulls Bouncy Castle 1.84, which has open advisories; keep the
    // Bouncy Castle modules on the patched 1.85 line.
    // Apache POI pulls log4j-api 2.24.3, which has an open advisory; keep it on
    // the patched 2.25.5 line.
    constraints {
        implementation(libs.bouncycastle.bcpkix)
        implementation(libs.log4j.api)
    }
}

tasks.jar {
    manifest.attributes["Automatic-Module-Name"] = moduleName
}
