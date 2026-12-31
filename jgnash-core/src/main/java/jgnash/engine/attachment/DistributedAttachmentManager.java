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
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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

    private volatile Path tempAttachmentPath;
    private volatile AttachmentTransferClient fileClient;
    private final Object lookupLock = new Object();
    private final Set<LookupFuture> activeLookups = new HashSet<>();
    private final Map<Path, DeliveredFile> deliveredResults = new ConcurrentHashMap<>();
    private boolean disconnected;
    private boolean cacheCleanupPending;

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
        synchronized (lookupLock) {
            if (disconnected) {
                future.completeExceptionally(new IOException("Attachment manager is disconnected"));
                return future;
            }
            activeLookups.add(future);
        }
        future.whenComplete((ignored, error) -> lookupSettled(future));
        try {
            executorService.execute(() -> runLookup(attachment, future));
        } catch (final RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    private void lookupSettled(final LookupFuture future) {
        final Path cleanupPath;
        synchronized (lookupLock) {
            activeLookups.remove(future);
            if (!disconnected || !cacheCleanupPending || !activeLookups.isEmpty()) {
                return;
            }
            cacheCleanupPending = false;
            cleanupPath = tempAttachmentPath;
            tempAttachmentPath = null;
        }
        cleanupCache(cleanupPath);
    }

    private void runLookup(final String attachment, final LookupFuture future) {
        try {
            if (future.isDone() || future.isCancelled()) {
                return;
            }
            startLookup(attachment, future);
        } catch (final RuntimeException | Error e) {
            logger.log(Level.WARNING, "Attachment lookup failed to start", e);
            failLookup(future, e);
        }
    }

    private void startLookup(final String attachment, final LookupFuture future) {
        if (future.isDone() || future.isCancelled()) {
            return;
        }
        final AttachmentTransferClient client = fileClient;
        final Path cacheRoot = tempAttachmentPath;
        if (client == null || cacheRoot == null || disconnected) {
            completeLookup(future, null);
            return;
        }
        final String name;
        try {
            name = Path.of(attachment).getFileName().toString();
            AttachmentStore.validateFileName(name, limits.maxAttachmentPathBytes());
        } catch (final IOException | RuntimeException e) {
            completeLookup(future, null);
            return;
        }
        if (!name.equals(attachment)) {
            completeLookup(future, null);
            return;
        }
        final Path cached = cacheRoot.resolve(name).normalize();
        if (!cached.getParent().equals(cacheRoot)) {
            completeLookup(future, null);
            return;
        }
        if (Files.isRegularFile(cached, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(cached)) {
            completeLookup(future, cached);
            return;
        }
        final CompletableFuture<Path> download;
        final boolean skipped;
        synchronized (future.lock) {
            if (future.cancelBeforeDownload || future.closedBeforeDownload
                    || future.isCancelled() || future.isDone()) {
                return;
            }
            if (disconnected || fileClient != client) {
                skipped = true;
                download = null;
            } else {
                skipped = false;
                download = client.download(name);
                future.download = download;
            }
        }
        if (skipped) {
            completeLookup(future, null);
            return;
        }
        // Bind completion to the transfer outcome instead of blocking a worker. Cancellation of
        // this lookup delegates to the download lifecycle; once the commit boundary has been
        // won cancellation is rejected and the actual move outcome is delivered even if the
        // manager disconnects while the move is still settling.
        download.whenComplete((downloaded, error) -> {
            if (error != null) {
                if (!(error instanceof CancellationException)) {
                    logger.log(Level.FINE, "Attachment download failed: " + error.getClass().getSimpleName());
                }
                completeLookup(future, null);
                return;
            }
            if (downloaded != null && Files.isRegularFile(downloaded, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(downloaded)) {
                completeLookup(future, downloaded);
            } else {
                completeLookup(future, null);
            }
        });
    }

    private void completeLookup(final LookupFuture future, final Path result) {
        synchronized (future.lock) {
            if (future.cancelBeforeDownload || future.closedBeforeDownload
                    || future.isCancelled() || future.isDone()) {
                return;
            }
            if (result != null) {
                // Retain the delivered cache file across disconnect cleanup so the caller can
                // open the path returned by the completed future. Retention is tied to this
                // file's identity, not its historical pathname.
                final Path normalized = result.toAbsolutePath().normalize();
                try {
                    deliveredResults.put(normalized, DeliveredFile.capture(normalized));
                } catch (final IOException | RuntimeException e) {
                    logger.log(Level.FINE, "Unable to record delivered attachment identity", e);
                }
            }
            future.complete(result);
        }
    }

    private record DeliveredFile(Object fileKey, long size, FileTime lastModified) {
        private static DeliveredFile capture(final Path path) throws IOException {
            final BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            return new DeliveredFile(attributes.fileKey(), attributes.size(),
                    attributes.lastModifiedTime());
        }

        private boolean matches(final Path candidate) {
            try {
                final BasicFileAttributes attributes = Files.readAttributes(candidate,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
                    return false;
                }
                return Objects.equals(fileKey, attributes.fileKey())
                        && size == attributes.size()
                        && lastModified.equals(attributes.lastModifiedTime());
            } catch (final IOException e) {
                return false;
            }
        }
    }

    private void failLookup(final LookupFuture future, final Throwable error) {
        synchronized (future.lock) {
            if (future.isDone() || future.isCancelled()) {
                return;
            }
            future.completeExceptionally(error instanceof IOException io ? io
                    : new IOException("Attachment lookup failed", error));
        }
    }

    private void abortLookupBeforeDownload(final LookupFuture future) {
        synchronized (future.lock) {
            if (future.isDone() || future.isCancelled() || future.download != null) {
                return;
            }
            future.closedBeforeDownload = true;
            future.complete(null);
        }
    }

    private final class LookupFuture extends CompletableFuture<Path> {
        private final Object lock = new Object();
        private CompletableFuture<Path> download;
        private boolean cancelBeforeDownload;
        private boolean closedBeforeDownload;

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
                // Suppress a synchronous transfer-completion callback from publishing a
                // result while cancellation of the underlying lifecycle is being arbitrated.
                cancelBeforeDownload = true;
                if (!current.cancel(mayInterruptIfRunning)) {
                    cancelBeforeDownload = false;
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
        final AttachmentTransferClient client;
        final List<LookupFuture> pending;
        synchronized (lookupLock) {
            disconnected = true;
            client = fileClient;
            fileClient = null;
            pending = new ArrayList<>(activeLookups);
        }
        if (client != null) {
            client.disconnectFromServer();
        }
        for (final LookupFuture future : pending) {
            abortLookupBeforeDownload(future);
        }
        executorService.shutdownNow();
        final Path cleanupPath;
        synchronized (lookupLock) {
            if (activeLookups.isEmpty()) {
                cacheCleanupPending = false;
                cleanupPath = tempAttachmentPath;
                tempAttachmentPath = null;
            } else {
                // A committed download is still settling its cache move; cleanup runs only
                // after every active lookup has received its transfer outcome.
                cacheCleanupPending = true;
                cleanupPath = null;
            }
        }
        if (cleanupPath != null) {
            cleanupCache(cleanupPath);
        }
    }

    private void cleanupCache(final Path cacheRoot) {
        if (cacheRoot == null) {
            return;
        }
        boolean retained = false;
        try (final DirectoryStream<Path> stream = Files.newDirectoryStream(cacheRoot)) {
            for (final Path path : stream) {
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                final Path normalized = path.toAbsolutePath().normalize();
                final DeliveredFile delivered = deliveredResults.get(normalized);
                if (delivered != null && delivered.matches(normalized)) {
                    if (!retained) {
                        cacheRoot.toFile().deleteOnExit();
                    }
                    normalized.toFile().deleteOnExit();
                    retained = true;
                    continue;
                }
                if (delivered != null) {
                    deliveredResults.remove(normalized, delivered);
                }
                Files.deleteIfExists(path);
            }
        } catch (final IOException e) {
            logger.log(Level.FINE, "Unable to clean attachment cache", e);
        }
        if (!retained) {
            try {
                Files.deleteIfExists(cacheRoot);
            } catch (final IOException e) {
                logger.log(Level.FINE, "Unable to delete attachment cache directory", e);
            }
        }
    }
}
