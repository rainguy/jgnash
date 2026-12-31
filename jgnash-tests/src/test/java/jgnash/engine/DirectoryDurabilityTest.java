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
    void directorySyncFailureIsFailClosedOutsideValidatedWindowsNtfsOpenFailure() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"));
        Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root bypasses directory permissions");
        final Path directory = Files.createDirectory(tempDir.resolve("durable-directory"));
        assertDoesNotThrow(() -> DirectoryDurability.forceDirectory(directory));

        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("---------"));
        try {
            assertThrows(AccessDeniedException.class,
                    () -> DirectoryDurability.forceDirectory(directory, false, null),
                    "Unix directory sync failures must remain fail-closed");
            assertThrows(AccessDeniedException.class,
                    () -> DirectoryDurability.forceDirectory(directory, true, "ext4"),
                    "Windows fallback must be scoped to a validated NTFS file store");
            assertThrows(AccessDeniedException.class,
                    () -> DirectoryDurability.forceDirectory(directory, false, "NTFS"),
                    "NTFS fallback must require the Windows platform");
            assertDoesNotThrow(() -> DirectoryDurability.forceDirectory(directory, true, "NTFS"),
                    "validated Windows NTFS directory-open failure may rely on NTFS journaling");
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
