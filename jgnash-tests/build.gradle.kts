plugins {
    id("jgnash.java-conventions")
}

description = "jGnash Core Test Classes"

var moduleName = "jgnash.tests"

dependencies {
    testImplementation(libs.commons.text)

    testImplementation(project(":jgnash-resources"))
    testImplementation(project(":jgnash-core"))
    testImplementation(project(":jgnash-bayes"))
    testImplementation(project(":jgnash-convert"))
    testImplementation(project(":jgnash-report-core"))

    testImplementation(libs.netty.codec)
    testImplementation(libs.xstream)

    testImplementation(libs.commons.collections)
    testImplementation(libs.commons.math)
    testImplementation(libs.pdfbox)
    testImplementation(libs.pdfbox.tools)

    // PDFBox pulls Bouncy Castle 1.84, which has open advisories; keep the
    // Bouncy Castle modules on the patched 1.85 line.
    constraints {
        testImplementation(libs.bouncycastle.bcpkix)
    }
}

jgnashTestLanes {
    integrationTest(
        "ApiTest",
        "jgnash.VersionTest",
        "jgnash.convert.importat.ofx.OfxExportText",
        "jgnash.engine.BinaryXStreamEngineTest",
        "jgnash.engine.DistributedLockTest",
        "jgnash.engine.EncryptedDistributedLockTest",
        "jgnash.engine.FileTransferTest",
        "jgnash.engine.InvestmentHistoryExchangeTest",
        "jgnash.engine.InvestmentPerformanceTest",
        "jgnash.engine.InvestmentTransactionTest",
        "jgnash.engine.JpaH2EngineTest",
        "jgnash.engine.JpaH2MvEngineTest",
        "jgnash.engine.JpaHsqlEngineTest",
        "jgnash.engine.TransactionTest",
        "jgnash.engine.XMLEngineTest",
        "jgnash.engine.net.security.IEXParserTest",
        "jgnash.engine.net.security.YahooEventParserTest",
        "jgnash.report.poi.BudgetResultsExportTest"
    )
    migrationTest("jgnash.engine.fixture.DataFormatFixtureCatalogTest")
    compatibilityTest("jgnash.engine.jpa.JpaCredentialDiagnosticsTest")
}

tasks.register<JavaExec>("generateDataFormatFixtures") {
    group = "verification"
    description = "Regenerates the synthetic persistence fixture payloads"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("jgnash.engine.fixture.DataFormatFixtureGenerator")
    args(layout.projectDirectory.dir("src/test/resources/jgnash/engine/fixtures").asFile.absolutePath)
}

tasks.register<JavaExec>("printDataFormatFixtureSummaries") {
    group = "verification"
    description = "Opens copied fixtures and prints independently derived semantic summaries"
    dependsOn(tasks.testClasses)
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("jgnash.engine.fixture.DataFormatFixtureSummaryPrinter")
    args(layout.projectDirectory.dir("src/test/resources/jgnash/engine/fixtures").asFile.absolutePath)
}

tasks.jar {
    manifest.attributes["Automatic-Module-Name"] = moduleName
}
