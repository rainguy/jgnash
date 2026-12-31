package jgnash.engine.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Level;
import java.util.logging.Logger;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.resource.util.OS;

/**
 * Secure attachment handler for a remote database.
 */
public class DistributedAttachmentManager implements AttachmentManager {

    private static final Logger logger = Logger.getLogger(DistributedAttachmentManager.class.getName());
    private static final String TEMP_ATTACHMENT_PATH = "jGnashTemp-";

    private final ExecutorService executorService = Executors.newCachedThreadPool();

    private final String host;
    private final int port;
    private final RemoteSecurityContext security;
    private final RemoteLimits limits;

    private Path tempAttachmentPath;
    private AttachmentTransferClient fileClient;

    public DistributedAttachmentManager(final String host, final int port,
                                        final RemoteSecurityContext security) {
        this.host = host;
        this.port = port;
        this.security = security;
        this.limits = security.limits();

        try {
            if (!OS.isSystemWindows()) {
                final EnumSet<PosixFilePermission> permissions = EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
                final FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(permissions);
                tempAttachmentPath = Files.createTempDirectory(TEMP_ATTACHMENT_PATH, attr);
                Files.setPosixFilePermissions(tempAttachmentPath, permissions);
            } else {
                tempAttachmentPath = Files.createTempDirectory(TEMP_ATTACHMENT_PATH);
            }
            fileClient = new AttachmentTransferClient(tempAttachmentPath);
        } catch (final IOException e) {
            logger.log(Level.SEVERE, "Unable to create secure attachment cache directory", e);
        }
    }

    @Override
    public boolean addAttachment(final Path path, final boolean copy) throws IOException {
        if (fileClient == null || tempAttachmentPath == null) {
            throw new IOException("Attachment client is not initialized");
        }
        if (path == null || Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
            throw new IOException("Attachment source must be a regular file");
        }
        fileClient.upload(path);
        cacheFileCopy(path);
        if (!copy) {
            Files.delete(path);
        }
        return true;
    }

    private void cacheFileCopy(final Path source) throws IOException {
        final String name = source.getFileName().toString();
        AttachmentStore.validateFileName(name, limits.maxAttachmentPathBytes());
        final Path target = tempAttachmentPath.resolve(name).normalize();
        if (!target.getParent().equals(tempAttachmentPath)) {
            throw new IOException("Attachment cache target escapes the cache directory");
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            final BasicFileAttributes attributes = Files.readAttributes(target, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
                throw new IOException("Attachment cache target is not a regular file");
            }
        }
        final Path temp;
        try {
            final FileAttribute<?>[] attributes;
            if (!OS.isSystemWindows()) {
                attributes = new FileAttribute[]{PosixFilePermissions.asFileAttribute(
                        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))};
            } else {
                attributes = new FileAttribute[0];
            }
            temp = Files.createTempFile(tempAttachmentPath, ".cache-", ".tmp", attributes);
        } catch (final IOException e) {
            throw new IOException("Unable to create attachment cache temp file", e);
        }
        try {
            try (InputStream inputStream = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(inputStream, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (!OS.isSystemWindows()) {
                Files.setPosixFilePermissions(target, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE));
            }
        } catch (final IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e instanceof IOException io ? io : new IOException("Unable to cache attachment", e);
        }
    }

    @Override
    public boolean removeAttachment(final String attachment) {
        if (fileClient == null) {
            return false;
        }
        final boolean result = fileClient.deleteFile(attachment);
        try {
            if (tempAttachmentPath != null) {
                final String name = Path.of(attachment).getFileName().toString();
                AttachmentStore.validateFileName(name, limits.maxAttachmentPathBytes());
                final Path cached = tempAttachmentPath.resolve(name).normalize();
                if (cached.getParent().equals(tempAttachmentPath)
                        && Files.isRegularFile(cached, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSymbolicLink(cached)) {
                    Files.deleteIfExists(cached);
                }
            }
        } catch (final IOException | RuntimeException ignored) {
            // cache cleanup is best effort
        }
        return result;
    }

    @Override
    public Future<Path> getAttachment(final String attachment) {
        final LookupFuture future = new LookupFuture();
        try {
            executorService.execute(() -> runLookup(attachment, future));
        } catch (final RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    private void runLookup(final String attachment, final LookupFuture future) {
        if (future.isCancelled()) {
            return;
        }
        final Path result = lookupAttachment(attachment, future);
        completeLookup(future, result);
    }

    private void completeLookup(final LookupFuture future, final Path result) {
        synchronized (future.lock) {
            if (future.cancelBeforeDownload || future.isCancelled() || future.isDone()) {
                return;
            }
            future.complete(result);
        }
    }

    private Path lookupAttachment(final String attachment, final LookupFuture future) {
        if (fileClient == null || tempAttachmentPath == null) {
            return null;
        }
        final String name;
        try {
            name = Path.of(attachment).getFileName().toString();
            AttachmentStore.validateFileName(name, limits.maxAttachmentPathBytes());
        } catch (final IOException | RuntimeException e) {
            return null;
        }
        if (!name.equals(attachment)) {
            return null;
        }
        final Path cached = tempAttachmentPath.resolve(name).normalize();
        if (!cached.getParent().equals(tempAttachmentPath)) {
            return null;
        }
        if (Files.isRegularFile(cached, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(cached)) {
            return cached;
        }
        final CompletableFuture<Path> download;
        synchronized (future.lock) {
            if (future.cancelBeforeDownload || future.isCancelled() || future.isDone()) {
                return null;
            }
            download = fileClient.download(name);
            future.download = download;
        }
        try {
            // Cancellation of this lookup delegates to the download lifecycle; once the commit
            // boundary has been won cancellation is rejected and the move outcome is returned.
            final Path downloaded = download.get();
            if (downloaded != null && Files.isRegularFile(downloaded, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(downloaded)) {
                return downloaded;
            }
            return null;
        } catch (final CancellationException e) {
            return null;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (final ExecutionException e) {
            logger.log(Level.FINE, "Attachment download failed: " + e.getClass().getSimpleName());
            return null;
        }
    }

    private final class LookupFuture extends CompletableFuture<Path> {
        private final Object lock = new Object();
        private CompletableFuture<Path> download;
        private boolean cancelBeforeDownload;

        @Override
        public boolean cancel(final boolean mayInterruptIfRunning) {
            synchronized (lock) {
                if (isDone()) {
                    return false;
                }
                final CompletableFuture<Path> current = download;
                if (current == null) {
                    cancelBeforeDownload = true;
                    return super.cancel(mayInterruptIfRunning);
                }
                if (!current.cancel(mayInterruptIfRunning)) {
                    return false;
                }
                return super.cancel(mayInterruptIfRunning);
            }
        }
    }

    public boolean connectToServer() {
        if (fileClient == null) {
            return false;
        }
        return fileClient.connectToServer(host, port, security);
    }

    public void disconnectFromServer() {
        if (fileClient != null) {
            fileClient.disconnectFromServer();
            fileClient = null;
        }
        executorService.shutdownNow();
        if (tempAttachmentPath != null) {
            try (final DirectoryStream<Path> stream = Files.newDirectoryStream(tempAttachmentPath)) {
                for (final Path path : stream) {
                    if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                        Files.deleteIfExists(path);
                    }
                }
            } catch (final IOException e) {
                logger.log(Level.FINE, "Unable to clean attachment cache", e);
            }
            try {
                Files.deleteIfExists(tempAttachmentPath);
            } catch (final IOException e) {
                logger.log(Level.FINE, "Unable to delete attachment cache directory", e);
            }
            tempAttachmentPath = null;
        }
    }
}
