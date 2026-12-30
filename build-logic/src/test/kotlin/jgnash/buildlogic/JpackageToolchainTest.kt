package jgnash.buildlogic

import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class JpackageToolchainTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `rejects a Java home without jpackage`() {
        val javaHome = Files.createDirectories(directory.resolve("jdk"))

        val exception = assertThrows(IllegalStateException::class.java) {
            JpackageToolchain.identity(javaHome.toFile(), "bin/jpackage")
        }

        assertTrue(exception.message!!.contains("jpackage was not found"))
        assertTrue(exception.message!!.contains(javaHome.toString()))
    }

    @Test
    fun `changes identity when the toolchain or its runtime metadata changes`() {
        val firstHome = Files.createDirectories(directory.resolve("jdk1"))
        val firstJpackage = Files.createDirectories(firstHome.resolve("bin")).resolve("jpackage")
        Files.writeString(firstJpackage, "#!/bin/sh\n")
        val firstJlink = Files.writeString(firstHome.resolve("bin/jlink"), "#!/bin/sh\n")
        val firstJmods = Files.createDirectories(firstHome.resolve("jmods"))
        val firstBaseJmod = Files.writeString(firstJmods.resolve("java.base.jmod"), "base")
        Files.writeString(firstHome.resolve("release"), "JAVA_VERSION=\"21.0.1\"\n")

        val secondHome = Files.createDirectories(directory.resolve("jdk2"))
        val secondJpackage = Files.createDirectories(secondHome.resolve("bin")).resolve("jpackage")
        Files.writeString(secondJpackage, "#!/bin/sh\n")
        Files.writeString(secondHome.resolve("bin/jlink"), "#!/bin/sh\n")
        Files.createDirectories(secondHome.resolve("jmods")).resolve("java.base.jmod").also {
            Files.writeString(it, "base")
        }
        Files.writeString(secondHome.resolve("release"), "JAVA_VERSION=\"21.0.1\"\n")

        val firstIdentity = JpackageToolchain.identity(firstHome.toFile(), "bin/jpackage")
        val secondIdentity = JpackageToolchain.identity(secondHome.toFile(), "bin/jpackage")
        assertNotEquals(firstIdentity, secondIdentity)

        Files.writeString(firstHome.resolve("release"), "JAVA_VERSION=\"21.0.2\"\n")
        val updatedIdentity = JpackageToolchain.identity(firstHome.toFile(), "bin/jpackage")
        assertNotEquals(firstIdentity, updatedIdentity)

        Files.writeString(firstJpackage, "#!/bin/sh\n# updated\n")
        val updatedJpackageIdentity = JpackageToolchain.identity(firstHome.toFile(), "bin/jpackage")
        assertNotEquals(updatedIdentity, updatedJpackageIdentity)

        Files.writeString(firstJlink, "#!/bin/sh\n# updated\n")
        val updatedJlinkIdentity = JpackageToolchain.identity(firstHome.toFile(), "bin/jpackage")
        assertNotEquals(updatedJpackageIdentity, updatedJlinkIdentity)

        Files.delete(firstBaseJmod)
        val updatedJmodsIdentity = JpackageToolchain.identity(firstHome.toFile(), "bin/jpackage")
        assertNotEquals(updatedJlinkIdentity, updatedJmodsIdentity)
    }
}
