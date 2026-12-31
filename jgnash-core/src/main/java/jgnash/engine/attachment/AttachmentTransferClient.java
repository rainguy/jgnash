package jgnash.engine.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteClientConnection;
import jgnash.engine.remote.RemoteClientDelegate;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteProtocol;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.engine.remote.RemoteSession;
import jgnash.util.DefaultDaemonThreadFactory;

/**
 * Secure client for attachment upload, download, and deletion.
 */
class AttachmentTransferClient {

    private static final Logger logger = Logger.getLogger(AttachmentTransferClient.class.getName());
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_PENDING_FRAMES = 64;
    private static final int PAUSE_READS_THRESHOLD = 48;
    private static final int RESUME_READS_THRESHOLD = 16;
    private static final int DOWNLOAD_OPEN = 0;
    private static final int DOWNLOAD_COMMITTED = 1;
    private static final int DOWNLOAD_CANCELLED = 2;

    private final Path tempDirectory;
    private final ThreadPoolExecutor serial = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_PENDING_FRAMES),
            new DefaultDaemonThreadFactory("jGnash Attachment Client"),
            new ThreadPoolExecutor.AbortPolicy());
    private final ExecutorService cleanup =
            Executors.newSingleThreadExecutor(new DefaultDaemonThreadFactory("jGnash Attachment Client Cleanup"));
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(new DefaultDaemonThreadFactory("jGnash Attachment Client Scheduler"));
    private final AtomicInteger queuedFrames = new AtomicInteger();
    private final AtomicBoolean terminated = new AtomicBoolean();
    private final Map<String, CompletableFuture<String>> uploadBegins = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Boolean>> uploadDones = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Boolean>> deleteDones = new ConcurrentHashMap<>();
    private final Map<String, DownloadState> downloads = new ConcurrentHashMap<>();
    private final AtomicLong requestCounter = new AtomicLong();

    private volatile RemoteClientConnection connection;
    private volatile RemoteLimits limits;

    private final class AttachmentClientDelegate implements RemoteClientDelegate {
        @Override
        public void onConnected(final RemoteSession session) {
            terminated.set(false);
        }

        @Override
        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
            if (terminated.get()) {
                return;
            }
            final int queued = queuedFrames.incrementAndGet();
            if (queued >= PAUSE_READS_THRESHOLD) {
                session.setReadsPaused(true);
            }
            try {
                serial.execute(() -> {
                    try {
                        if (!terminated.get()) {
                            processFrame(session, frame);
                        }
                    } finally {
                        final int remaining = queuedFrames.decrementAndGet();
                        if (remaining <= RESUME_READS_THRESHOLD && !terminated.get()) {
                            session.setReadsPaused(false);
                        }
                    }
                });
            } catch (final RejectedExecutionException e) {
                queuedFrames.decrementAndGet();
                if (!terminated.get() && session.isOpen()) {
                    terminated.set(true);
                    session.failOverload("Attachment client frame queue is full");
                }
            }
        }

        @Override
        public void onClosed(final RemoteSession session) {
            terminated.set(true);
            failAll(new IOException("Remote attachment connection closed"));
        }
    }

    AttachmentTransferClient(final Path tempDirectory) {
        this.tempDirectory = tempDirectory;
    }

    boolean connectToServer(final String host, final int port, final RemoteSecurityContext context) {
        this.limits = context.limits();
        connection = new RemoteClientConnection(context, host, port, RemoteChannel.ATTACHMENT,
                new AttachmentClientDelegate());
        return connection.connect();
    }

    boolean upload(final Path file) throws IOException {
        final RemoteClientConnection current = connection;
        if (current == null || !current.isConnected()) {
            throw new IOException("Remote attachment connection is not open");
        }
        if (file == null || Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
            throw new IOException("Attachment source must be a regular file");
        }
        final String name = file.getFileName().toString();
        AttachmentStore.validateFileName(name, limits.maxAttachmentPathBytes());
        final long size = Files.size(file);
        if (size > limits.maxAttachmentBytes()) {
            throw new IOException("Attachment exceeds the configured maximum size");
        }
        final long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(limits.attachmentTransferTimeoutMillis());
        final String requestId = nextRequestId();
        final CompletableFuture<String> beginFuture = new CompletableFuture<>();
        uploadBegins.put(requestId, beginFuture);
        try {
            final RemoteSession.FlowWriteResult beginResult = current.sendFlowControlled(
                    RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    RemoteProtocol.payloadUtf8(requestId + " " + RemoteProtocol.encodeBase64Url(name) + " " + size),
                    remainingMillis(deadlineNanos), () -> !current.isConnected());
            if (beginResult != RemoteSession.FlowWriteResult.COMMITTED) {
                if (beginResult == RemoteSession.FlowWriteResult.INDETERMINATE) {
                    current.close();
                }
                throw new IOException("Attachment upload timed out before the server accepted it");
            }
            final String transferId = await(beginFuture, "Attachment upload was rejected",
                    remainingMillis(deadlineNanos));
            final CompletableFuture<Boolean> doneFuture = new CompletableFuture<>();
            uploadDones.put(transferId, doneFuture);
            try {
                try (InputStream inputStream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    final byte[] buffer = new byte[RemoteProtocol.ATTACHMENT_CHUNK_SIZE];
                    int read;
                    while ((read = inputStream.read(buffer)) >= 0 && !doneFuture.isDone()) {
                        if (read > 0) {
                            final String encoded = Base64.getEncoder()
                                    .encodeToString(java.util.Arrays.copyOf(buffer, read));
                            final RemoteSession.FlowWriteResult chunkResult = current.sendFlowControlled(
                                    RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                                    RemoteProtocol.payloadUtf8(transferId + " " + encoded),
                                    remainingMillis(deadlineNanos),
                                    () -> doneFuture.isDone() || !current.isConnected());
                            if (chunkResult != RemoteSession.FlowWriteResult.COMMITTED) {
                                if (chunkResult == RemoteSession.FlowWriteResult.INDETERMINATE) {
                                    current.close();
                                }
                                if (doneFuture.isDone()) {
                                    break;
                                }
                                throw new IOException("Attachment upload timed out or was cancelled");
                            }
                        }
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    failAll(new IOException("Attachment upload was interrupted", e));
                    current.close();
                    throw new IOException("Attachment upload failed", e);
                } catch (final IOException | RemoteSecurityException e) {
                    failAll(new IOException("Attachment upload was interrupted", e));
                    current.close();
                    throw new IOException("Attachment upload failed", e);
                }
                if (doneFuture.isDone()) {
                    throw new IOException("Attachment upload was rejected");
                }
                final RemoteSession.FlowWriteResult endResult = current.sendFlowControlled(
                        RemoteOpcodes.ATTACH_UPLOAD_END,
                        RemoteProtocol.payloadUtf8(transferId), remainingMillis(deadlineNanos),
                        () -> doneFuture.isDone() || !current.isConnected());
                if (endResult != RemoteSession.FlowWriteResult.COMMITTED) {
                    if (endResult == RemoteSession.FlowWriteResult.INDETERMINATE) {
                        current.close();
                    }
                    if (doneFuture.isDone()) {
                        throw new IOException("Attachment upload was rejected");
                    }
                    throw new IOException("Attachment upload timed out before finalization");
                }
                final Boolean ok = await(doneFuture, "Attachment upload was rejected",
                        remainingMillis(deadlineNanos));
                if (!Boolean.TRUE.equals(ok)) {
                    throw new IOException("Attachment upload was rejected");
                }
                return true;
            } finally {
                uploadDones.remove(transferId, doneFuture);
            }
        } catch (final RemoteSecurityException e) {
            throw new IOException("Attachment upload failed", e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Attachment upload was interrupted", e);
        } finally {
            uploadBegins.remove(requestId, beginFuture);
        }
    }

    CompletableFuture<Path> download(final String name) {
        final DownloadFuture future = new DownloadFuture();
        final RemoteClientConnection current = connection;
        if (current == null || !current.isConnected() || terminated.get()) {
            future.completeExceptionally(new IOException("Remote attachment connection is not open"));
            return future;
        }
        try {
            AttachmentStore.validateFileName(name, limits.maxAttachmentPathBytes());
        } catch (final IOException e) {
            future.completeExceptionally(e);
            return future;
        }
        final String requestId = nextRequestId();
        final DownloadState state = new DownloadState(requestId, name, future);
        future.state = state;
        downloads.put(requestId, state);
        try {
            final ScheduledFuture<?> deadline = scheduler.schedule(
                    () -> failDownload(state, new IOException("Attachment download timeout")),
                    limits.attachmentTransferTimeoutMillis(), TimeUnit.MILLISECONDS);
            state.deadline = deadline;
            if (state.lifecycle.get() != DOWNLOAD_OPEN && deadline != null) {
                deadline.cancel(false);
            }
        } catch (final RuntimeException e) {
            // A concurrent disconnect can shut down the deadline scheduler after the
            // connection check; settle the future and remove the partial download state.
            failDownload(state, new IOException("Unable to register attachment download deadline", e));
            return future;
        }
        if (terminated.get()) {
            failDownload(state, new IOException("Remote attachment connection closed"));
            return future;
        }
        try {
            current.send(RemoteOpcodes.ATTACH_DOWNLOAD,
                    RemoteProtocol.payloadUtf8(requestId + " " + RemoteProtocol.encodeBase64Url(name)));
        } catch (final RemoteSecurityException e) {
            failDownload(state, new IOException("Attachment download request failed", e));
            return future;
        } catch (final RuntimeException e) {
            failDownload(state, new IOException("Attachment download request failed", e));
            return future;
        }
        if (terminated.get()) {
            failDownload(state, new IOException("Remote attachment connection closed"));
        }
        return future;
    }

    boolean deleteFile(final String attachment) {
        final RemoteClientConnection current = connection;
        if (current == null || !current.isConnected()) {
            return false;
        }
        final String requestId = nextRequestId();
        final CompletableFuture<Boolean> future = new CompletableFuture<>();
        deleteDones.put(requestId, future);
        try {
            // The server only accepts a single file name; strip any accidental client-side path component
            final String name = Path.of(attachment).getFileName().toString();
            AttachmentStore.validateFileName(name, limits.maxAttachmentPathBytes());
            current.send(RemoteOpcodes.ATTACH_DELETE,
                    RemoteProtocol.payloadUtf8(requestId + " " + RemoteProtocol.encodeBase64Url(name)));
            return Boolean.TRUE.equals(await(future, "Attachment deletion was rejected",
                    limits.attachmentTransferTimeoutMillis()));
        } catch (final Exception e) {
            logger.log(Level.FINE, "Attachment deletion failed: " + e.getClass().getSimpleName());
            return false;
        } finally {
            deleteDones.remove(requestId, future);
        }
    }

    private void processFrame(final RemoteSession session, final RemoteFrame frame) {
        try {
            final String text = RemoteProtocol.decodeUtf8(frame.payload(),
                    connection != null && limits != null ? limits.maxMessageBytes() : Integer.MAX_VALUE);
            switch (frame.opcode()) {
                case RemoteOpcodes.ATTACH_UPLOAD_READY -> {
                    final String[] fields = RemoteProtocol.strictFields(text, 2);
                    RemoteProtocol.validateRequestId(fields[0]);
                    RemoteProtocol.validateToken(fields[1]);
                    final CompletableFuture<String> future = uploadBegins.remove(fields[0]);
                    if (future != null) {
                        future.complete(fields[1]);
                    }
                }
                case RemoteOpcodes.ATTACH_UPLOAD_ERROR -> {
                    final String[] fields = RemoteProtocol.strictFields(text, 2);
                    RemoteProtocol.validateRequestId(fields[0]);
                    final CompletableFuture<String> future = uploadBegins.remove(fields[0]);
                    if (future != null) {
                        future.completeExceptionally(new IOException("Attachment upload rejected: " + fields[1]));
                    }
                }
                case RemoteOpcodes.ATTACH_UPLOAD_DONE -> {
                    final String[] fields = RemoteProtocol.strictFields(text, 2);
                    RemoteProtocol.validateToken(fields[0]);
                    final CompletableFuture<Boolean> future = uploadDones.remove(fields[0]);
                    if (future != null) {
                        future.complete("OK".equals(fields[1]));
                    }
                }
                case RemoteOpcodes.ATTACH_DOWNLOAD_BEGIN -> handleDownloadBegin(text);
                case RemoteOpcodes.ATTACH_DOWNLOAD_CHUNK -> handleDownloadChunk(text);
                case RemoteOpcodes.ATTACH_DOWNLOAD_END -> handleDownloadEnd(text);
                case RemoteOpcodes.ATTACH_DOWNLOAD_ERROR -> {
                    final String[] fields = RemoteProtocol.strictFields(text, 2);
                    RemoteProtocol.validateRequestId(fields[0]);
                    final DownloadState state = downloads.get(fields[0]);
                    if (state != null) {
                        failDownload(state, new IOException("Attachment download rejected: " + fields[1]));
                    }
                }
                case RemoteOpcodes.ATTACH_DELETE_DONE -> {
                    final String[] fields = RemoteProtocol.strictFields(text, 2);
                    RemoteProtocol.validateRequestId(fields[0]);
                    final CompletableFuture<Boolean> future = deleteDones.remove(fields[0]);
                    if (future != null) {
                        future.complete("OK".equals(fields[1]));
                    }
                }
                case RemoteOpcodes.ATTACH_ERROR -> {
                    final String[] fields = RemoteProtocol.strictFields(text, 2);
                    final boolean reserved = "UPLOAD".equals(fields[0]) || "DOWNLOAD".equals(fields[0]);
                    if (!reserved) {
                        throw new RemoteSecurityException("Unexpected attachment error frame");
                    }
                }
                default -> throw new RemoteSecurityException("Unexpected attachment client opcode");
            }
        } catch (final RemoteSecurityException e) {
            logger.warning("Malformed attachment server frame: " + e.getClass().getSimpleName());
            terminated.set(true);
            session.failProtocol("Malformed attachment server payload");
        }
    }

    private void handleDownloadBegin(final String text) throws RemoteSecurityException {
        final String[] fields = RemoteProtocol.strictFields(text, 2);
        RemoteProtocol.validateRequestId(fields[0]);
        final long size;
        try {
            size = Long.parseLong(fields[1]);
        } catch (final NumberFormatException e) {
            throw new RemoteSecurityException("Invalid attachment download size", e);
        }
        final DownloadState state = downloads.get(fields[0]);
        if (state == null) {
            return;
        }
        if (size < 0 || size > limits.maxAttachmentBytes()) {
            failDownload(state, new IOException("Attachment download size is invalid"));
            return;
        }
        synchronized (state) {
            if (state.lifecycle.get() != DOWNLOAD_OPEN) {
                return;
            }
            if (state.tempPath != null) {
                throw new RemoteSecurityException("Duplicate attachment download begin");
            }
            state.expectedSize = size;
            try {
                final Path temp = createTempFile();
                final List<FileAttribute<?>> attributes = new ArrayList<>();
                if (Files.getFileStore(tempDirectory)
                        .supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class)) {
                    attributes.add(PosixFilePermissions.asFileAttribute(
                            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
                }
                final Set<OpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS);
                state.channel = FileChannel.open(temp, options, attributes.toArray(new FileAttribute<?>[0]));
                state.tempPath = temp;
            } catch (final IOException | RuntimeException e) {
                failDownload(state, new IOException("Unable to create attachment download temp file", e));
            }
        }
    }

    private void handleDownloadChunk(final String text) throws RemoteSecurityException {
        final String[] fields = RemoteProtocol.strictFields(text, 2);
        RemoteProtocol.validateRequestId(fields[0]);
        final byte[] chunk;
        try {
            chunk = Base64.getDecoder().decode(fields[1]);
        } catch (final IllegalArgumentException e) {
            throw new RemoteSecurityException("Invalid attachment download chunk", e);
        }
        if (chunk.length == 0 || chunk.length > RemoteProtocol.ATTACHMENT_CHUNK_SIZE) {
            throw new RemoteSecurityException("Attachment download chunk size is invalid");
        }
        final DownloadState state = downloads.get(fields[0]);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.lifecycle.get() != DOWNLOAD_OPEN) {
                return;
            }
            if (state.channel == null || state.expectedSize < 0
                    || state.received + chunk.length > state.expectedSize) {
                failDownload(state, new IOException("Attachment download exceeds declared size"));
                return;
            }
            try {
                final ByteBuffer buffer = ByteBuffer.wrap(chunk);
                while (buffer.hasRemaining()) {
                    state.channel.write(buffer);
                }
                if (state.lifecycle.get() != DOWNLOAD_OPEN) {
                    return;
                }
                state.received += chunk.length;
            } catch (final IOException e) {
                failDownload(state, new IOException("Unable to write attachment download chunk", e));
            }
        }
    }

    private void handleDownloadEnd(final String text) throws RemoteSecurityException {
        RemoteProtocol.validateRequestId(text);
        final DownloadState state = downloads.get(text);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.lifecycle.get() != DOWNLOAD_OPEN) {
                return;
            }
            if (state.channel == null || state.expectedSize < 0 || state.received != state.expectedSize
                    || state.tempPath == null) {
                failDownload(state, new IOException("Attachment download size mismatch"));
                return;
            }
            try {
                state.channel.force(false);
                state.channel.close();
                state.channel = null;
                final Path finalPath = tempDirectory.resolve(state.name).normalize();
                if (!finalPath.getParent().equals(tempDirectory)) {
                    throw new IOException("Attachment download target escapes the cache directory");
                }
                if (Files.exists(finalPath, LinkOption.NOFOLLOW_LINKS)) {
                    final BasicFileAttributes attributes = Files.readAttributes(finalPath,
                            BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
                        throw new IOException("Attachment download target is not a regular file");
                    }
                }
                // Commit boundary: once committed, a concurrent disconnect must not fail the
                // future; either the move completes and is reported as success, or a cancel
                // that won the CAS prevents publication entirely.
                if (!state.lifecycle.compareAndSet(DOWNLOAD_OPEN, DOWNLOAD_COMMITTED)) {
                    return;
                }
                try {
                    Files.move(state.tempPath, finalPath, StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (final AtomicMoveNotSupportedException e) {
                    throw new IOException("Atomic attachment move is not supported", e);
                }
                state.tempPath = null;
                if (state.deadline != null) {
                    state.deadline.cancel(false);
                }
                try {
                    // Keep the committed state tracked while completion callbacks run so a
                    // concurrent disconnect lets the serial worker finish the handoff instead
                    // of interrupting it.
                    state.future.complete(finalPath);
                } finally {
                    downloads.remove(state.requestId, state);
                }
            } catch (final IOException e) {
                if (state.lifecycle.compareAndSet(DOWNLOAD_COMMITTED, DOWNLOAD_CANCELLED)) {
                    finishCancelled(state, e);
                } else {
                    failDownload(state, e);
                }
            }
        }
    }

    private boolean cancelOpenDownload(final DownloadState state) {
        if (!state.lifecycle.compareAndSet(DOWNLOAD_OPEN, DOWNLOAD_CANCELLED)) {
            return false;
        }
        downloads.remove(state.requestId, state);
        final ScheduledFuture<?> deadline = state.deadline;
        if (deadline != null) {
            deadline.cancel(false);
        }
        scheduleDownloadRelease(state);
        return true;
    }

    private void failDownload(final DownloadState state, final IOException error) {
        if (!cancelOpenDownload(state)) {
            return;
        }
        state.future.completeExceptionally(error);
    }

    private final class DownloadFuture extends CompletableFuture<Path> {
        private DownloadState state;

        @Override
        public boolean cancel(final boolean mayInterruptIfRunning) {
            final DownloadState current = state;
            if (current != null && !cancelOpenDownload(current)) {
                // Commit won or the download already settled; report the real move outcome.
                return false;
            }
            return super.cancel(mayInterruptIfRunning);
        }
    }

    private void finishCancelled(final DownloadState state, final IOException error) {
        if (state.deadline != null) {
            state.deadline.cancel(false);
        }
        downloads.remove(state.requestId, state);
        if (state.channel != null) {
            try {
                state.channel.close();
            } catch (final IOException ignored) {
                // ignore
            }
            state.channel = null;
        }
        if (state.tempPath != null) {
            try {
                Files.deleteIfExists(state.tempPath);
            } catch (final IOException ignored) {
                // ignore
            }
            state.tempPath = null;
        }
        state.future.completeExceptionally(error);
    }

    private void failAll(final IOException error) {
        for (final Map.Entry<String, CompletableFuture<String>> entry : uploadBegins.entrySet()) {
            uploadBegins.remove(entry.getKey(), entry.getValue());
            entry.getValue().completeExceptionally(error);
        }
        for (final Map.Entry<String, CompletableFuture<Boolean>> entry : uploadDones.entrySet()) {
            uploadDones.remove(entry.getKey(), entry.getValue());
            entry.getValue().completeExceptionally(error);
        }
        for (final Map.Entry<String, CompletableFuture<Boolean>> entry : deleteDones.entrySet()) {
            deleteDones.remove(entry.getKey(), entry.getValue());
            entry.getValue().completeExceptionally(error);
        }
        final List<DownloadState> states = new ArrayList<>(downloads.values());
        for (final DownloadState state : states) {
            // Cancellation is an atomic CAS independent of the state monitor so a blocked disk
            // operation cannot delay failure reporting. A download that already crossed the
            // commit boundary keeps its monitor protected move and reports its actual outcome.
            failDownload(state, error);
        }
    }

    private void scheduleDownloadRelease(final DownloadState state) {
        try {
            cleanup.execute(() -> releaseDownloadResources(state));
        } catch (final RejectedExecutionException e) {
            try {
                Thread.ofVirtual().name("jGnash Attachment Client Release").start(
                        () -> releaseDownloadResources(state));
            } catch (final RuntimeException fallback) {
                logger.log(Level.WARNING, "Unable to schedule attachment download cleanup", fallback);
            }
        }
    }

    private void releaseDownloadResources(final DownloadState state) {
        synchronized (state) {
            if (state.lifecycle.get() != DOWNLOAD_CANCELLED) {
                return;
            }
            if (state.channel != null) {
                try {
                    state.channel.close();
                } catch (final IOException ignored) {
                    // ignore
                }
                state.channel = null;
            }
            if (state.tempPath != null) {
                try {
                    Files.deleteIfExists(state.tempPath);
                } catch (final IOException ignored) {
                    // ignore
                }
                state.tempPath = null;
            }
        }
    }

    private Path createTempFile() throws IOException {
        for (int attempt = 0; attempt < 10; attempt++) {
            final byte[] random = new byte[16];
            RANDOM.nextBytes(random);
            final StringBuilder token = new StringBuilder(32);
            for (final byte value : random) {
                token.append(Character.forDigit((value >> 4) & 0xf, 16));
                token.append(Character.forDigit(value & 0xf, 16));
            }
            final Path candidate = tempDirectory.resolve(".download-" + token + ".tmp");
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }
        throw new IOException("Unable to allocate attachment download temp file");
    }

    private String nextRequestId() {
        return "r" + requestCounter.incrementAndGet() + "-" + Long.toHexString(RANDOM.nextLong());
    }

    private static <T> T await(final CompletableFuture<T> future, final String errorMessage,
                               final long timeoutMillis) throws IOException {
        try {
            return future.get(Math.max(1L, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(errorMessage, e);
        } catch (final TimeoutException e) {
            throw new IOException(errorMessage + " (timeout)", e);
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException(errorMessage, e.getCause());
        }
    }

    private static long remainingMillis(final long deadlineNanos) throws IOException {
        final long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            throw new IOException("Attachment upload timed out");
        }
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    private boolean hasCommittedDownloads() {
        for (final DownloadState state : downloads.values()) {
            if (state.lifecycle.get() == DOWNLOAD_COMMITTED) {
                return true;
            }
        }
        return false;
    }

    void disconnectFromServer() {
        terminated.set(true);
        final RemoteClientConnection current = connection;
        connection = null;
        if (current != null) {
            current.close();
        }
        failAll(new IOException("Remote attachment connection closed"));
        // A download that crossed the commit boundary is completing its atomic cache move;
        // let its serial worker finish and report the real outcome instead of interrupting it.
        if (hasCommittedDownloads()) {
            serial.shutdown();
        } else {
            serial.shutdownNow();
        }
        scheduler.shutdownNow();
        cleanup.shutdown();
        logger.info("Disconnected from the secure attachment server");
    }

    private static final class DownloadState {
        private final String requestId;
        private final String name;
        private CompletableFuture<Path> future;
        private Path tempPath;
        private FileChannel channel;
        private long expectedSize = -1;
        private long received;
        private final AtomicInteger lifecycle = new AtomicInteger(DOWNLOAD_OPEN);
        private volatile ScheduledFuture<?> deadline;

        private DownloadState(final String requestId, final String name, final CompletableFuture<Path> future) {
            this.requestId = requestId;
            this.name = name;
            this.future = future;
        }
    }
}
