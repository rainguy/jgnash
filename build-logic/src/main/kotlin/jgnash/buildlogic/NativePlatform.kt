package jgnash.buildlogic

import java.util.Locale

/**
 * Supported host targets for unsigned `jpackage` application images.
 *
 * The layout values are relative to the image directory created by `jpackage`
 * (`<dest>/<imageDirectoryName>`). They match the locations used by the
 * plugin loader and the bundled documentation.
 */
data class NativePlatform(
    val id: String,
    val fxClassifier: String,
    val imageDirectoryName: String,
    val appJarsDirectory: String,
    val pluginDirectory: String,
    val docsDirectory: String,
    val runtimeDirectory: String,
    val runtimeHomeDirectory: String,
    val launcher: String,
    val icon: String,
    val jpackageExecutable: String,
    val glassLibraryEntry: String,
) {
    val isWindows: Boolean
        get() = id == WINDOWS_X64

    fun isJavaFxJar(fileName: String): Boolean =
        fileName.startsWith("javafx-") && fileName.endsWith(".jar")

    fun isForeignJavaFxJar(fileName: String): Boolean =
        isJavaFxJar(fileName) && !fileName.endsWith("-$fxClassifier.jar")

    companion object {
        private const val LINUX_X64 = "linux-x64"
        private const val WINDOWS_X64 = "windows-x64"
        private const val MACOS_AARCH64 = "macos-aarch64"

        val linuxX64 = NativePlatform(
            id = LINUX_X64,
            fxClassifier = "linux",
            imageDirectoryName = "jGnash",
            appJarsDirectory = "lib/app",
            // jGnash-core lives in lib/app, and the plugin loader resolves
            // `../plugins` relative to that jar's parent directory.
            pluginDirectory = "lib/plugins",
            docsDirectory = "docs",
            runtimeDirectory = "lib/runtime",
            runtimeHomeDirectory = "lib/runtime",
            launcher = "bin/jGnash",
            icon = "deployfx/gnome-money.png",
            jpackageExecutable = "bin/jpackage",
            glassLibraryEntry = "libglass.so",
        )

        val windowsX64 = NativePlatform(
            id = WINDOWS_X64,
            fxClassifier = "win",
            imageDirectoryName = "jGnash",
            appJarsDirectory = "app",
            // The Windows app image places jars directly under app/, so the
            // plugin loader resolves plugins/ at the image root.
            pluginDirectory = "plugins",
            docsDirectory = "docs",
            runtimeDirectory = "runtime",
            runtimeHomeDirectory = "runtime",
            launcher = "jGnash.exe",
            icon = "deployfx/gnome-money.ico",
            jpackageExecutable = "bin/jpackage.exe",
            glassLibraryEntry = "glass.dll",
        )

        val macosAarch64 = NativePlatform(
            id = MACOS_AARCH64,
            fxClassifier = "mac-aarch64",
            imageDirectoryName = "jGnash.app",
            appJarsDirectory = "Contents/app",
            // The macOS app image resolves plugins/ under Contents/.
            pluginDirectory = "Contents/plugins",
            docsDirectory = "Contents/docs",
            // jpackage reports the macOS runtime bundle under Contents/runtime,
            // while the Java runtime home and its release file live under
            // Contents/runtime/Contents/Home.
            runtimeDirectory = "Contents/runtime",
            runtimeHomeDirectory = "Contents/runtime/Contents/Home",
            launcher = "Contents/MacOS/jGnash",
            icon = "deployfx/gnome-money.icns",
            jpackageExecutable = "bin/jpackage",
            glassLibraryEntry = "libglass.dylib",
        )

        val supported: List<NativePlatform> = listOf(linuxX64, windowsX64, macosAarch64)

        /**
         * Returns the packaging target for the host, or null when the host is
         * outside the supported packaging matrix in ADR 0008.
         */
        fun detect(osName: String, osArch: String): NativePlatform? {
            val os = osName.lowercase(Locale.ROOT)
            val arch = osArch.lowercase(Locale.ROOT)
            val x64 = arch in setOf("x86_64", "amd64")
            val aarch64 = arch in setOf("aarch64", "arm64")

            return when {
                os.startsWith("linux") && x64 -> linuxX64
                os.startsWith("windows") && x64 -> windowsX64
                (os.startsWith("mac") || os == "darwin") && aarch64 -> macosAarch64
                else -> null
            }
        }

        fun unsupportedMessage(osName: String, osArch: String): String {
            val targets = supported.joinToString(", ") { it.id }
            return "Unsupported native packaging host '$osName/$osArch'. " +
                "Supported packaging targets are $targets (ADR 0008)."
        }
    }
}
