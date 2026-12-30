/*
 * jGnash, a personal finance application
 * Copyright (C) 2001-2020 Craig Cavanaugh
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package jgnash.engine.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * In-process attachment manager backed by the same path-safe {@link AttachmentStore}
 * used by the remote attachment server.
 */
public final class StoreAttachmentManager implements AttachmentManager {

    private static final Logger logger = Logger.getLogger(StoreAttachmentManager.class.getName());
    private static final int BUFFER_SIZE = 4096;

    private final AttachmentStore store;
    private final ExecutorService executorService = Executors.newCachedThreadPool();

    public StoreAttachmentManager(final AttachmentStore store) {
        this.store = store;
    }

    @Override
    public boolean addAttachment(final Path path, final boolean copy) throws IOException {
        if (path == null) {
            throw new IOException("Missing attachment source path");
        }
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
            throw new IOException("Attachment source must be a regular file");
        }
        final String name = path.getFileName().toString();
        final long size = Files.size(path);
        final AttachmentStore.UploadHandle handle = store.openUpload(name, size);
        try (final InputStream inputStream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            final byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = inputStream.read(buffer)) >= 0) {
                if (read > 0) {
                    handle.write(Arrays.copyOf(buffer, read));
                }
            }
            handle.finish();
        } catch (final IOException | RuntimeException e) {
            handle.abort();
            throw e instanceof IOException io ? io : new IOException("Unable to store attachment", e);
        }
        if (!copy) {
            Files.delete(path);
        }
        return true;
    }

    @Override
    public boolean removeAttachment(final String attachment) {
        try {
            return store.delete(attachment);
        } catch (final IOException e) {
            logger.log(Level.WARNING, "Unable to remove attachment: " + e.getMessage());
            return false;
        }
    }

    @Override
    public Future<Path> getAttachment(final String attachment) {
        return executorService.submit(() -> store.existingPath(attachment));
    }
}
