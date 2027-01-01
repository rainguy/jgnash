package jgnash.buildlogic

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativePlatformTest {
    @Test
    fun `detects the supported packaging targets`() {
        assertEquals(NativePlatform.linuxX64, NativePlatform.detect("Linux", "amd64"))
        assertEquals(NativePlatform.linuxX64, NativePlatform.detect("Linux", "x86_64"))
        assertEquals(NativePlatform.windowsX64, NativePlatform.detect("Windows 11", "amd64"))
        assertEquals(NativePlatform.macosAarch64, NativePlatform.detect("Mac OS X", "aarch64"))
        assertEquals(NativePlatform.macosAarch64, NativePlatform.detect("Darwin", "arm64"))
    }

    @Test
    fun `rejects hosts outside the supported packaging matrix`() {
        assertNull(NativePlatform.detect("Linux", "aarch64"))
        assertNull(NativePlatform.detect("Mac OS X", "x86_64"))
        assertNull(NativePlatform.detect("FreeBSD", "amd64"))

        val message = NativePlatform.unsupportedMessage("Linux", "aarch64")
        assertTrue(message.contains("linux-x64, windows-x64, macos-aarch64"))
        assertTrue(message.contains("ADR 0008"))
    }

    @Test
    fun `excludes JavaFX classifiers for other operating systems`() {
        val linux = NativePlatform.linuxX64

        assertFalse(linux.isForeignJavaFxJar("javafx-graphics-21.0.12-linux.jar"))
        assertTrue(linux.isForeignJavaFxJar("javafx-graphics-21.0.12-win.jar"))
        assertTrue(linux.isForeignJavaFxJar("javafx-graphics-21.0.12-mac-aarch64.jar"))
        assertFalse(linux.isForeignJavaFxJar("jgnash-fx-3.7.8.jar"))

        val mac = NativePlatform.macosAarch64
        assertFalse(mac.isForeignJavaFxJar("javafx-base-21.0.12-mac-aarch64.jar"))
        assertTrue(mac.isForeignJavaFxJar("javafx-base-21.0.12-linux.jar"))
    }

    @Test
    fun `uses host layouts matching jpackage output`() {
        assertEquals("lib/app", NativePlatform.linuxX64.appJarsDirectory)
        assertEquals("lib/plugins", NativePlatform.linuxX64.pluginDirectory)
        assertEquals("app", NativePlatform.windowsX64.appJarsDirectory)
        assertEquals("plugins", NativePlatform.windowsX64.pluginDirectory)
        assertEquals("Contents/app", NativePlatform.macosAarch64.appJarsDirectory)
        assertEquals("Contents/plugins", NativePlatform.macosAarch64.pluginDirectory)
        assertTrue(NativePlatform.windowsX64.launcher.endsWith(".exe"))
        assertTrue(NativePlatform.windowsX64.jpackageExecutable.endsWith(".exe"))
    }

    @Test
    fun `separates the macOS runtime bundle from the Java runtime home`() {
        assertEquals("Contents/runtime", NativePlatform.macosAarch64.runtimeDirectory)
        assertEquals(
            "Contents/runtime/Contents/Home",
            NativePlatform.macosAarch64.runtimeHomeDirectory,
        )
        assertEquals(NativePlatform.linuxX64.runtimeDirectory, NativePlatform.linuxX64.runtimeHomeDirectory)
        assertEquals(NativePlatform.windowsX64.runtimeDirectory, NativePlatform.windowsX64.runtimeHomeDirectory)
    }
}
