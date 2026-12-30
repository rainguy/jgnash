package jgnash.buildlogic

import java.io.File
import java.security.MessageDigest
import java.util.HexFormat

/**
 * Identity of the JDK toolchain that produces a `jpackage` application image.
 *
 * The identity is used as a Gradle task input so changing the selected Java 21
 * installation, its `jpackage` tool, or its runtime metadata invalidates a
 * previously built image.
 */
object JpackageToolchain {
    fun identity(javaHome: File, jpackageExecutable: String): String {
        val executable = javaHome.resolve(jpackageExecutable)
        if (!executable.isFile) {
            throw IllegalStateException("jpackage was not found in the Java 21 toolchain: $executable")
        }
        val release = javaHome.resolve("release")
        val jlink = executable.parentFile.resolve(if (executable.name.endsWith(".exe")) "jlink.exe" else "jlink")
        return listOf(
            javaHome.absolutePath,
            executable.absolutePath,
            sha256(executable),
            if (jlink.isFile) sha256(jlink) else "missing",
            if (release.isFile) sha256(release) else "missing",
            directoryDigest(javaHome.resolve("jmods")),
        ).joinToString("|")
    }

    private fun directoryDigest(directory: File): String {
        if (!directory.isDirectory) return "missing"
        val digest = MessageDigest.getInstance("SHA-256")
        val files = directory.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.relativeTo(directory).invariantSeparatorsPath }
            .toList()
        digest.update("jmods:${files.size}\n".toByteArray(Charsets.UTF_8))
        for (file in files) {
            digest.update(file.relativeTo(directory).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(sha256Bytes(file))
            digest.update(0)
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun sha256(file: File): String = HexFormat.of().formatHex(sha256Bytes(file))

    private fun sha256Bytes(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest()
    }
}
