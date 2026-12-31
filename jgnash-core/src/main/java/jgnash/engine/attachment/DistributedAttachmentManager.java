package jgnash.engine.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
    private static final String DELIVERED_ATTACHMENT_PATH = "jGnashDelivered-";

    private final ExecutorService executorService = Executors.newCachedThreadPool();

    private final String host;
    private final int port;
    private final RemoteSecurityContext security;
    private final RemoteLimits limits;

    private volatile Path tempAttachmentPath;
    private volatile Path deliveredAttachmentPath;
    private volatile AttachmentTransferClient fileClient;
    private final Object lookupLock = new Object();
    private final Set<LookupFuture> activeLookups = new HashSet<>();
    private final Map<String, Set<Path>> deliveredByName = new ConcurrentHashMap<>();
    private boolean disconnected;
    private boolean cacheCleanupPending;
    private int pendingHandoffs;

    public DistributedAttachmentManager(final String host, final int port,
                                        final RemoteSecurityContext security) {
        this.host = host;
        this.port = port;
        this.security = security;
        this.limits = security.limits();

        Path cache = null;
        Path delivered = null;
        try {
            cache = createSecureTempDirectory(null, TEMP_ATTACHMENT_PATH);
            delivered = createSecureTempDirectory(null, DELIVERED_ATTACHMENT_PATH);
            // Register the handoff root before any child so JVM-exit deletion processes
            // children first and can remove the root after them.
            delivered.toFile().deleteOnExit();
            tempAttachmentPath = cache;
            deliveredAttachmentPath = delivered;
            fileClient = new AttachmentTransferClient(cache);
        } catch (final IOException e) {
            deleteQuietly(cache);
            deleteQuietly(delivered);
            logger.log(Level.SEVERE, "Unable to create secure attachment cache directory", e);
        }
    }

    private static Path createSecureTempDirectory(final Path parent, final String prefix)
            throws IOException {
        final Path directory;
        if (!OS.isSystemWindows()) {
            final EnumSet<PosixFilePermission> permissions = EnumSet.of(PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);
            final FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(permissions);
            directory = parent == null ? Files.createTempDirectory(prefix, attr)
                    : Files.createTempDirectory(parent, prefix, attr);
            Files.setPosixFilePermissions(directory, permissions);
        } else {
            directory = parent == null ? Files.createTempDirectory(prefix)
                    : Files.createTempDirectory(parent, prefix);
        }
        return directory;
    }

    private static void deleteQuietly(final Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (final IOException ignored) {
                // best effort cleanup of an unusable cache layout
            }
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
                final Set<Path> handoffs = deliveredByName.remove(name);
                if (handoffs != null) {
                    for (final Path handoff : handoffs) {
                        Files.deleteIfExists(handoff);
                        final Path generation = handoff.getParent();
                        if (generation != null) {
                            Files.deleteIfExists(generation);
                        }
                    }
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
            if (!disconnected || !cacheCleanupPending || !activeLookups.isEmpty()
                    || pendingHandoffs > 0) {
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
        // won cancellation is rejected and the actual handoff outcome is delivered even if the
        // manager disconnects while the handoff copy is still settling.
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
        final Path handoffSource;
        final Path deliveredRoot;
        synchronized (future.lock) {
            if (future.cancelBeforeDownload || future.closedBeforeDownload
                    || future.isCancelled() || future.isDone()) {
                return;
            }
            final Path cacheRoot = tempAttachmentPath;
            if (result == null || cacheRoot == null) {
                future.complete(result);
                return;
            }
            final Path normalized = result.toAbsolutePath().normalize();
            final Path normalizedCache = cacheRoot.toAbsolutePath().normalize();
            if (!normalized.startsWith(normalizedCache) || normalized.equals(normalizedCache)) {
                // Results outside the cache directory are never touched by cache cleanup.
                future.complete(result);
                return;
            }
            handoffSource = normalized;
            deliveredRoot = deliveredAttachmentPath;
            if (deliveredRoot == null) {
                logger.warning("Delivered attachment handoff directory is unavailable");
                future.complete(null);
                return;
            }
        }
        // A result inside the shared cache directory is copied into a separately owned
        // handoff location before the caller receives it, leaving the cache entry available to
        // concurrent readers and protecting the delivered file from cache replacement or
        // disconnect cleanup. Storage I/O runs outside the future monitor so cancellation and
        // disconnect never block on the copy.
        beginHandoff();
        Path handoff = null;
        try {
            handoff = copyDeliveredResult(handoffSource, deliveredRoot);
            if (handoff != null) {
                trackDeliveredResult(handoff);
            }
        } finally {
            endHandoff();
        }
        boolean discard = false;
        synchronized (future.lock) {
            if (future.cancelBeforeDownload || future.closedBeforeDownload
                    || future.isCancelled() || future.isDone()) {
                discard = true;
            } else {
                future.complete(handoff);
            }
        }
        if (discard) {
            // Decide under the monitor, then perform the unlink outside it so disconnect or
            // cancellation never waits on stalled storage I/O.
            discardDeliveredResult(handoff);
        }
    }

    Path copyDeliveredResult(final Path source, final Path deliveredRoot) {
        final Path generation;
        try {
            generation = createSecureTempDirectory(deliveredRoot, "handoff-");
        } catch (final IOException | RuntimeException e) {
            logger.log(Level.WARNING, "Unable to create delivered attachment handoff directory", e);
            return null;
        }
        final String name = source.getFileName().toString();
        final Path handoff = generation.resolve(name).normalize();
        if (handoff.getParent() == null || !handoff.getParent().equals(generation)) {
            deleteQuietly(generation);
            logger.warning("Delivered attachment handoff escapes its owned directory");
            return null;
        }
        Path temp = null;
        try {
            final FileAttribute<?>[] attributes;
            if (!OS.isSystemWindows()) {
                attributes = new FileAttribute[]{PosixFilePermissions.asFileAttribute(
                        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))};
            } else {
                attributes = new FileAttribute[0];
            }
            temp = Files.createTempFile(generation, ".handoff-", ".tmp", attributes);
            try (InputStream inputStream = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(inputStream, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            if (!OS.isSystemWindows()) {
                Files.setPosixFilePermissions(temp, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE));
            }
            try {
                Files.move(temp, handoff, StandardCopyOption.ATOMIC_MOVE);
            } catch (final AtomicMoveNotSupportedException e) {
                Files.move(temp, handoff);
            }
            temp = null;
            generation.toFile().deleteOnExit();
            handoff.toFile().deleteOnExit();
            return handoff;
        } catch (final IOException | RuntimeException e) {
            if (temp != null) {
                deleteQuietly(temp);
            }
            deleteQuietly(generation);
            logger.log(Level.WARNING, "Unable to copy delivered attachment into owned handoff storage", e);
            return null;
        }
    }

    private void trackDeliveredResult(final Path handoff) {
        final String name = handoff.getFileName().toString();
        deliveredByName.computeIfAbsent(name, ignored -> ConcurrentHashMap.newKeySet()).add(handoff);
    }

    void discardDeliveredResult(final Path handoff) {
        if (handoff == null) {
            return;
        }
        final String name = handoff.getFileName().toString();
        final Set<Path> handoffs = deliveredByName.get(name);
        if (handoffs != null) {
            handoffs.remove(handoff);
            if (handoffs.isEmpty()) {
                deliveredByName.remove(name, handoffs);
            }
        }
        try {
            Files.deleteIfExists(handoff);
            final Path generation = handoff.getParent();
            if (generation != null) {
                Files.deleteIfExists(generation);
            }
        } catch (final IOException | RuntimeException ignored) {
            // best effort cleanup of a discarded handoff
        }
    }

    private void beginHandoff() {
        synchronized (lookupLock) {
            pendingHandoffs++;
        }
    }

    private void endHandoff() {
        final Path cleanupPath;
        synchronized (lookupLock) {
            pendingHandoffs--;
            if (!disconnected || !cacheCleanupPending || !activeLookups.isEmpty()
                    || pendingHandoffs > 0) {
                return;
            }
            cacheCleanupPending = false;
            cleanupPath = tempAttachmentPath;
            tempAttachmentPath = null;
        }
        cleanupCache(cleanupPath);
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
        // Let an already-running committed handoff copy finish on any worker instead of
        // interrupting its storage I/O; pending handoff accounting defers cache cleanup.
        executorService.shutdown();
        final Path cleanupPath;
        synchronized (lookupLock) {
            if (activeLookups.isEmpty() && pendingHandoffs == 0) {
                cacheCleanupPending = false;
                cleanupPath = tempAttachmentPath;
                tempAttachmentPath = null;
            } else {
                // A committed download is still settling its cache handoff copy; cleanup runs
                // only after every active lookup and pending handoff has settled.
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
        try (final DirectoryStream<Path> stream = Files.newDirectoryStream(cacheRoot)) {
            for (final Path path : stream) {
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Files.deleteIfExists(path);
            }
        } catch (final IOException e) {
            logger.log(Level.FINE, "Unable to clean attachment cache", e);
        }
        try {
            Files.deleteIfExists(cacheRoot);
        } catch (final IOException e) {
            logger.log(Level.FINE, "Unable to delete attachment cache directory", e);
        }
    }
}
