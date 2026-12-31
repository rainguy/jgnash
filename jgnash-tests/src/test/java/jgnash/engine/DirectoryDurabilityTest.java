/*
 * jGnash, a personal finance application
 * Copyright (C) 2001-2020 Craig Cavanaugh
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package jgnash.engine;

import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DirectoryDurabilityTest {

    @TempDir
    Path tempDir;

    @Test
    void unixDirectorySyncFailureRemainsFailClosedWhileWindowsUnsupportedIsTolerated() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"));
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root bypasses directory permissions");
        final Path directory = Files.createDirectory(tempDir.resolve("durable-directory"));
        assertDoesNotThrow(() -> DirectoryDurability.forceDirectory(directory));

        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("---------"));
        try {
            assertThrows(AccessDeniedException.class,
                    () -> DirectoryDurability.forceDirectory(directory, false),
                    "Unix directory sync failures must remain fail-closed");
            assertDoesNotThrow(() -> DirectoryDurability.forceDirectory(directory, true),
                    "Windows cannot open directory channels and must tolerate the unsupported barrier");
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
