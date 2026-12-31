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

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * Directory-entry durability barrier shared by ledger and attachment storage.
 *
 * <p>Unix filesystems persist a renamed directory entry only after the parent directory is
 * forced. Java's {@link FileChannel} cannot open a directory on Windows and throws
 * {@link AccessDeniedException} when opening the channel there. Only that open-time failure on
 * a validated NTFS file store is tolerated, relying on NTFS metadata journaling while callers
 * still force the file content itself. Force and close failures, every non-NTFS filesystem, and
 * every other platform remain fail-closed.</p>
 */
public final class DirectoryDurability {

    private static final boolean WINDOWS = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).startsWith("windows");

    private DirectoryDurability() {
    }

    public static void forceDirectory(final Path directory) throws IOException {
        if (directory == null) {
            throw new IOException("Directory durability sync requires a directory");
        }
        final String fileStoreType = WINDOWS ? Files.getFileStore(directory).type() : null;
        forceDirectory(directory, WINDOWS, fileStoreType);
    }

    static void forceDirectory(final Path directory, final boolean windows,
                               final String fileStoreType) throws IOException {
        if (directory == null) {
            throw new IOException("Directory durability sync requires a directory");
        }
        final boolean tolerateWindowsOpenFailure = windows && "ntfs".equalsIgnoreCase(fileStoreType);
        final FileChannel channel;
        try {
            channel = FileChannel.open(directory, StandardOpenOption.READ);
        } catch (final AccessDeniedException e) {
            if (tolerateWindowsOpenFailure) {
                return;
            }
            throw e;
        } catch (final UnsupportedOperationException e) {
            if (tolerateWindowsOpenFailure) {
                return;
            }
            throw new IOException("Directory durability sync is not supported by this filesystem", e);
        }
        // Once the channel is open, force and close failures are always fatal.
        try (channel) {
            channel.force(true);
        }
    }
}
