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
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import jgnash.engine.remote.RemoteLimits;

/**
 * Path-safe, atomic attachment storage rooted at the real attachment directory.
 * Enforces single-component file names, no symlinks, owner-only permissions where supported,
 * bounded sizes, per-file upload serialization, and atomic finalization.
 */
public class AttachmentStore {

    private static final Logger logger = Logger.getLogger(AttachmentStore.class.getName());
    private static final String TEMP_PREFIX = ".jgnash-upload-";
    private static final String TEMP_SUFFIX = ".tmp";
    static final String STAGING_DIRECTORY_NAME = ".jgnash-staging";
    private static final Set<String> WINDOWS_RESERVED_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<Path> ACTIVE_TEMP_PATHS = ConcurrentHashMap.newKeySet();
    private static final Object TARGET_RESERVATION_LOCK = new Object();
    private static final Map<String, TargetReservation> ACTIVE_TARGETS = new HashMap<>();

    private final Path configuredRoot;
    private final RemoteLimits limits;
    private final Map<String, UploadHandle> activeUploads = new ConcurrentHashMap<>();
    private final ThreadLocal<TargetReservation> pendingUploadReservation = new ThreadLocal<>();

    private volatile Path realRoot;
    private volatile Path stagingDirectory;
    private boolean posix;
    private volatile boolean caseInsensitive;

    public AttachmentStore(final Path root, final RemoteLimits limits) {
        this.configuredRoot = root.toAbsolutePath().normalize();
        this.limits = limits;
    }

    String rootIdentity() {
        final Path root = realRoot;
        return root == null ? null : targetIdentity(root);
    }

    public synchronized Path ensureRoot() throws IOException {
        if (realRoot != null) {
            return realRoot;
        }
        final Path root = configuredRoot;
        if (Files.isSymbolicLink(root)) {
            throw new IOException("Attachment root must not be a symbolic link");
        }
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            final BasicFileAttributes attributes =
                    Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
                throw new IOException("Attachment root must be a real directory");
            }
        } else {
            if (root.getParent() != null) {
                Files.createDirectories(root.getParent());
            }
            Files.createDirectory(root, directoryAttributes(root));
        }
        final Path real = root.toRealPath();
        if (Files.isSymbolicLink(real) || !Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Attachment root is not a real directory");
        }
        final Path staging = real.resolve(STAGING_DIRECTORY_NAME);
        if (Files.isSymbolicLink(staging)) {
            throw new IOException("Attachment staging directory must not be a symbolic link");
        }
        if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) {
            final BasicFileAttributes attributes =
                    Files.readAttributes(staging, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || !attributes.isDirectory()) {
                throw new IOException("Attachment staging path must be a real directory");
            }
        } else {
            Files.createDirectory(staging, directoryAttributes(real));
        }
        final Path realStaging = staging.toRealPath();
        if (Files.isSymbolicLink(realStaging) || !Files.isDirectory(realStaging, LinkOption.NOFOLLOW_LINKS)
                || realStaging.getParent() == null || !realStaging.getParent().equals(real)) {
            throw new IOException("Attachment staging directory is not a real directory inside the root");
        }
        this.posix = Files.getFileStore(real).supportsFileAttributeView(PosixFileAttributeView.class);
        this.caseInsensitive = isCaseInsensitiveFileSystem(realStaging);
        setOwnerOnlyDirectory(realStaging);
        setOwnerOnlyDirectory(real);
        this.stagingDirectory = realStaging;
        realRoot = real;
        return realRoot;
    }

    /**
     * Probes whether the attachment root filesystem treats names case-insensitively so
     * reservations use a filesystem-equivalent target identity.
     */
    protected boolean isCaseInsensitiveFileSystem(final Path root) throws IOException {
        final byte[] random = new byte[8];
        RANDOM.nextBytes(random);
        final StringBuilder token = new StringBuilder(16);
        for (final byte value : random) {
            token.append(Character.forDigit((value >> 4) & 0xf, 16));
            token.append(Character.forDigit(value & 0xf, 16));
        }
        final String probeName = TEMP_PREFIX + "case-probe-" + token + TEMP_SUFFIX;
        final Path probe = root.resolve(probeName);
        final Set<OpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        try {
            Files.newByteChannel(probe, options).close();
            final String alternate = probeName.toUpperCase(Locale.ROOT);
            try {
                return !alternate.equals(probeName)
                        && Files.exists(root.resolve(alternate), LinkOption.NOFOLLOW_LINKS);
            } catch (final RuntimeException e) {
                return false;
            }
        } finally {
            try {
                Files.deleteIfExists(probe);
            } catch (final IOException ignored) {
                // best effort probe cleanup
            }
        }
    }

    private String targetIdentity(final Path target) {
        final String normalized = Normalizer.normalize(
                target.toAbsolutePath().normalize().toString(), Normalizer.Form.NFC);
        return normalized.toLowerCase(Locale.ROOT);
    }

    Path stagingDirectory() {
        return stagingDirectory;
    }

    private static TargetReservation tryReserveTarget(final String identity) {
        synchronized (TARGET_RESERVATION_LOCK) {
            if (ACTIVE_TARGETS.containsKey(identity)) {
                return null;
            }
            final TargetReservation reservation = new TargetReservation(identity);
            ACTIVE_TARGETS.put(identity, reservation);
            return reservation;
        }
    }

    private static void releaseTargetReservation(final TargetReservation reservation) {
        if (reservation == null) {
            return;
        }
        synchronized (TARGET_RESERVATION_LOCK) {
            ACTIVE_TARGETS.remove(reservation.identity, reservation);
        }
    }

    private TargetReservation claimUploadReservation(final Path target) {
        final TargetReservation pending = pendingUploadReservation.get();
        pendingUploadReservation.remove();
        if (pending != null && pending.identity.equals(targetIdentity(target))) {
            return pending;
        }
        if (pending != null) {
            releaseTargetReservation(pending);
        }
        final TargetReservation reservation = tryReserveTarget(targetIdentity(target));
        if (reservation == null) {
            throw new IllegalStateException("Attachment upload is already in progress");
        }
        return reservation;
    }

    private static final class TargetReservation {
        private final String identity;
        private final java.util.concurrent.atomic.AtomicBoolean released =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        private TargetReservation(final String identity) {
            this.identity = identity;
        }
    }

    private FileAttribute<?>[] directoryAttributes(final Path probe) {
        try {
            if (Files.getFileStore(probe.getParent() != null ? probe.getParent() : probe)
                    .supportsFileAttributeView(PosixFileAttributeView.class)) {
                return new FileAttribute[]{PosixFilePermissions.asFileAttribute(
                        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.OWNER_EXECUTE))};
            }
        } catch (final IOException ignored) {
            // fall through to default attributes
        }
        return new FileAttribute[0];
    }

    private void setOwnerOnlyDirectory(final Path directory) throws IOException {
        try {
            if (Files.getFileStore(directory).supportsFileAttributeView(PosixFileAttributeView.class)) {
                Files.setPosixFilePermissions(directory, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE));
            }
        } catch (final UnsupportedOperationException ignored) {
            // non-POSIX filesystems rely on documented host ACLs
        }
    }

    private void setOwnerOnlyFile(final Path file) {
        try {
            if (posix) {
                Files.setPosixFilePermissions(file, EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE));
            }
        } catch (final IOException | UnsupportedOperationException e) {
            logger.log(Level.FINE, "Unable to set owner-only attachment permissions", e);
        }
    }

    public static void validateFileName(final String name, final int maxBytes) throws IOException {
        if (name == null || name.isEmpty()) {
            throw new IOException("Attachment file name is empty");
        }
        if (name.length() > 255 || name.getBytes(StandardCharsets.UTF_8).length > Math.min(maxBytes, 4096)) {
            throw new IOException("Attachment file name exceeds the configured maximum");
        }
        if (".".equals(name) || "..".equals(name)) {
            throw new IOException("Attachment file name is not allowed");
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.indexOf('\0') >= 0) {
            throw new IOException("Attachment file name contains forbidden path characters");
        }
        if (name.charAt(0) == '.' || name.charAt(0) == ' ' || name.charAt(0) == '~'
                || name.charAt(name.length() - 1) == '.' || name.charAt(name.length() - 1) == ' ') {
            throw new IOException("Attachment file name has forbidden leading or trailing characters");
        }
        for (int i = 0; i < name.length(); i++) {
            final char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IOException("Attachment file name contains control characters");
            }
            final boolean allowed = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-' || c == ' ';
            if (!allowed) {
                throw new IOException("Attachment file name uses unsupported characters");
            }
        }
        final int dot = name.indexOf('.');
        final String base = (dot > 0 ? name.substring(0, dot) : name).replaceAll("[ .]+$", "").toUpperCase(Locale.ROOT);
        if (WINDOWS_RESERVED_NAMES.contains(base)) {
            throw new IOException("Attachment file name is reserved");
        }
        try {
            final Path path = Path.of(name);
            if (path.isAbsolute() || path.getNameCount() != 1) {
                throw new IOException("Attachment file name must be a single path component");
            }
        } catch (final RuntimeException e) {
            throw new IOException("Attachment file name is invalid", e);
        }
    }

    private Path resolveTarget(final Path root, final String name) throws IOException {
        final Path target = root.resolve(name).normalize();
        if (!target.startsWith(root) || !target.getParent().equals(root)) {
            throw new IOException("Attachment path escapes the attachment root");
        }
        return target;
    }

    private static void rejectUnsafeExistingTarget(final Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            final BasicFileAttributes attributes =
                    Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink()) {
                throw new IOException("Attachment target must not be a symbolic link");
            }
            if (!attributes.isRegularFile()) {
                throw new IOException("Attachment target must be a regular file");
            }
        }
    }

    public UploadHandle openUpload(final String name, final long declaredSize) throws IOException {
        final Path root = ensureRoot();
        validateFileName(name, limits.maxAttachmentPathBytes());
        if (declaredSize < 0 || declaredSize > limits.maxAttachmentBytes()) {
            throw new IOException("Attachment size exceeds the configured maximum");
        }
        final Path target = resolveTarget(root, name);
        final TargetReservation reservation = tryReserveTarget(targetIdentity(target));
        if (reservation == null) {
            throw new IOException("Attachment upload is already in progress");
        }
        Path tempPath = null;
        FileChannel channel = null;
        UploadHandle handle = null;
        try {
            rejectUnsafeExistingTarget(target);
            pendingUploadReservation.set(reservation);
            tempPath = createTempFile();
            channel = openTempChannel(tempPath);
            handle = createUploadHandle(name, tempPath, channel, declaredSize);
            pendingUploadReservation.remove();
            if (activeUploads.putIfAbsent(name, handle) != null) {
                handle.abort();
                handle = null;
                throw new IOException("Attachment upload is already in progress");
            }
            return handle;
        } catch (final IOException | RuntimeException e) {
            pendingUploadReservation.remove();
            if (handle != null) {
                handle.abort();
            } else {
                if (channel != null) {
                    try {
                        channel.close();
                    } catch (final IOException ignored) {
                        // best effort cleanup
                    }
                }
                if (tempPath != null) {
                    final Path normalizedTemp = tempPath.toAbsolutePath().normalize();
                    try {
                        Files.deleteIfExists(tempPath);
                    } catch (final IOException ignored) {
                        // best effort cleanup
                    }
                    ACTIVE_TEMP_PATHS.remove(normalizedTemp);
                }
                releaseTargetReservation(reservation);
            }
            throw e instanceof IOException io ? io : new IOException("Unable to open attachment upload", e);
        }
    }

    protected UploadHandle createUploadHandle(final String name, final Path tempPath, final FileChannel channel,
                                              final long declaredSize) {
        return new UploadHandle(this, name, tempPath, channel, declaredSize);
    }

    private Path createTempFile() throws IOException {
        final Path staging = stagingDirectory;
        if (staging == null) {
            throw new IOException("Attachment staging directory is not initialized");
        }
        for (int attempt = 0; attempt < 10; attempt++) {
            final byte[] random = new byte[16];
            RANDOM.nextBytes(random);
            final StringBuilder token = new StringBuilder(32);
            for (final byte value : random) {
                token.append(Character.forDigit((value >> 4) & 0xf, 16));
                token.append(Character.forDigit(value & 0xf, 16));
            }
            final Path candidate = staging.resolve(TEMP_PREFIX + token + TEMP_SUFFIX);
            final Path normalized = candidate.toAbsolutePath().normalize();
            if (!ACTIVE_TEMP_PATHS.add(normalized)) {
                continue;
            }
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
            ACTIVE_TEMP_PATHS.remove(normalized);
        }
        throw new IOException("Unable to allocate a temporary attachment file");
    }

    private FileChannel openTempChannel(final Path tempPath) throws IOException {
        final List<FileAttribute<?>> attributes = new ArrayList<>();
        if (posix) {
            attributes.add(PosixFilePermissions.asFileAttribute(
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
        }
        final Set<OpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        final Path normalized = tempPath.toAbsolutePath().normalize();
        ACTIVE_TEMP_PATHS.add(normalized);
        try {
            return FileChannel.open(tempPath, options, attributes.toArray(new FileAttribute<?>[0]));
        } catch (final IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tempPath);
            } catch (final IOException ignored) {
                // best effort cleanup
            }
            ACTIVE_TEMP_PATHS.remove(normalized);
            throw e instanceof IOException io ? io : new IOException("Unable to create temporary attachment", e);
        }
    }

    public DownloadHandle openDownload(final String name) throws IOException {
        final Path root = ensureRoot();
        validateFileName(name, limits.maxAttachmentPathBytes());
        final Path target = resolveTarget(root, name);
        final BasicFileAttributes attributes = Files.readAttributes(target, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink()) {
            throw new IOException("Attachment must not be a symbolic link");
        }
        if (!attributes.isRegularFile()) {
            throw new IOException("Attachment is not a regular file");
        }
        final long size = attributes.size();
        if (size > limits.maxAttachmentBytes()) {
            throw new IOException("Attachment size exceeds the configured maximum");
        }
        final InputStream inputStream = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS);
        return new DownloadHandle(target, inputStream, size);
    }

    public boolean delete(final String name) throws IOException {
        final Path root = ensureRoot();
        validateFileName(name, limits.maxAttachmentPathBytes());
        final Path target = resolveTarget(root, name);
        final TargetReservation reservation = tryReserveTarget(targetIdentity(target));
        if (reservation == null) {
            throw new IOException("Attachment is being finalized");
        }
        try {
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            final BasicFileAttributes attributes = Files.readAttributes(target, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink()) {
                throw new IOException("Attachment must not be a symbolic link");
            }
            if (!attributes.isRegularFile()) {
                throw new IOException("Attachment deletion refuses non-regular files");
            }
            deleteTarget(target);
            return true;
        } finally {
            releaseTargetReservation(reservation);
        }
    }

    protected void deleteTarget(final Path target) throws IOException {
        Files.delete(target);
    }

    public Path existingPath(final String name) {
        try {
            final Path root = ensureRoot();
            validateFileName(name, limits.maxAttachmentPathBytes());
            final Path target = resolveTarget(root, name);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            final BasicFileAttributes attributes = Files.readAttributes(target, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
                return null;
            }
            return target;
        } catch (final IOException e) {
            return null;
        }
    }

    long maxAttachmentBytes() {
        return limits.maxAttachmentBytes();
    }

    int maxAttachmentPathBytes() {
        return limits.maxAttachmentPathBytes();
    }

    public void cleanupTemporaryFiles() {
        try {
            ensureRoot();
            final Path staging = stagingDirectory;
            if (staging == null) {
                return;
            }
            final Set<Path> protectedTemps = new HashSet<>();
            for (final UploadHandle handle : activeUploads.values()) {
                final Path tempPath = handle.tempPath();
                if (tempPath != null) {
                    protectedTemps.add(tempPath.toAbsolutePath().normalize());
                }
            }
            try (final DirectoryStream<Path> stream = Files.newDirectoryStream(staging, TEMP_PREFIX + "*" + TEMP_SUFFIX)) {
                for (final Path path : stream) {
                    final Path normalized = path.toAbsolutePath().normalize();
                    if (protectedTemps.contains(normalized) || ACTIVE_TEMP_PATHS.contains(normalized)) {
                        continue;
                    }
                    try {
                        if (!Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                            Files.deleteIfExists(path);
                        }
                    } catch (final IOException e) {
                        logger.log(Level.FINE, "Unable to remove stale attachment temp file", e);
                    }
                }
            }
        } catch (final IOException e) {
            logger.log(Level.FINE, "Unable to clean attachment temporary files", e);
        }
    }

    void removeActiveUpload(final String name, final UploadHandle handle) {
        activeUploads.remove(name, handle);
    }

    public static class UploadHandle {
        private static final int STATE_ACTIVE = 0;
        private static final int STATE_FINALIZING = 1;
        private static final int STATE_FINISHED = 2;
        private static final int STATE_ABORTED = 3;

        private final AttachmentStore store;
        private final String name;
        private final Path tempPath;
        private final Path targetPath;
        private final TargetReservation targetReservation;
        private final FileChannel channel;
        private final long declaredSize;
        private final java.util.concurrent.atomic.AtomicInteger state =
                new java.util.concurrent.atomic.AtomicInteger(STATE_ACTIVE);
        private final java.util.concurrent.atomic.AtomicBoolean physicalCleanupStarted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.CountDownLatch physicalCleanupDone =
                new java.util.concurrent.CountDownLatch(1);
        private long written;

        protected UploadHandle(final AttachmentStore store, final String name, final Path tempPath,
                               final FileChannel channel, final long declaredSize) {
            this.store = store;
            this.name = name;
            this.tempPath = tempPath;
            this.targetPath = store.realRoot.resolve(name).toAbsolutePath().normalize();
            this.channel = channel;
            this.declaredSize = declaredSize;
            this.targetReservation = store.claimUploadReservation(targetPath);
            ACTIVE_TEMP_PATHS.add(tempPath.toAbsolutePath().normalize());
        }

        private void releaseTargetReservation() {
            if (targetReservation != null && targetReservation.released.compareAndSet(false, true)) {
                AttachmentStore.releaseTargetReservation(targetReservation);
            }
        }

        public String name() {
            return name;
        }

        Path tempPath() {
            return tempPath;
        }

        public long declaredSize() {
            return declaredSize;
        }

        public synchronized void write(final byte[] data) throws IOException {
            if (state.get() != STATE_ACTIVE) {
                throw new IOException("Attachment upload is not active");
            }
            if (data == null) {
                throw new IOException("Missing attachment chunk");
            }
            if (written + data.length > declaredSize) {
                throw new IOException("Attachment upload exceeds its declared size");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            written += data.length;
        }

        public synchronized Path finish() throws IOException {
            return finish(() -> true);
        }

        public synchronized Path finish(final BooleanSupplier commitGate) throws IOException {
            if (!state.compareAndSet(STATE_ACTIVE, STATE_FINALIZING)) {
                throw new IOException("Attachment upload is not active");
            }
            boolean finished = false;
            try {
                if (written != declaredSize) {
                    throw new IOException("Attachment upload size does not match the declared size");
                }
                forceChannel();
                if (state.get() != STATE_FINALIZING) {
                    throw new IOException("Attachment upload was aborted during finalization");
                }
                closeChannel();
                final Path root = store.realRoot;
                final Path target = store.resolveTarget(root, name);
                rejectUnsafeExistingTarget(target);
                if (state.get() != STATE_FINALIZING) {
                    throw new IOException("Attachment upload was aborted during finalization");
                }
                if (commitGate != null && !commitGate.getAsBoolean()) {
                    throw new IOException("Attachment upload was cancelled before commit");
                }
                if (!state.compareAndSet(STATE_FINALIZING, STATE_FINISHED)) {
                    throw new IOException("Attachment upload was aborted during finalization");
                }
                moveTempToTarget(target);
                store.setOwnerOnlyFile(target);
                finished = true;
                return target;
            } catch (final IOException | RuntimeException e) {
                state.compareAndSet(STATE_FINALIZING, STATE_ABORTED);
                state.compareAndSet(STATE_FINISHED, STATE_ABORTED);
                runPhysicalCleanup();
                throw e;
            } finally {
                if (finished) {
                    store.removeActiveUpload(name, this);
                    ACTIVE_TEMP_PATHS.remove(tempPath.toAbsolutePath().normalize());
                    releaseTargetReservation();
                    physicalCleanupStarted.set(true);
                    physicalCleanupDone.countDown();
                }
            }
        }

        protected void forceChannel() throws IOException {
            channel.force(false);
        }

        protected void closeChannel() throws IOException {
            channel.close();
        }

        protected void moveTempToTarget(final Path target) throws IOException {
            try {
                Files.move(tempPath, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException e) {
                throw new IOException("Atomic attachment move is not supported", e);
            }
        }

        public void abort() {
            while (true) {
                final int current = state.get();
                if (current == STATE_FINISHED) {
                    awaitPhysicalCleanupDone();
                    store.removeActiveUpload(name, this);
                    return;
                }
                if (current == STATE_ABORTED) {
                    runPhysicalCleanup();
                    return;
                }
                if (state.compareAndSet(current, STATE_ABORTED)) {
                    runPhysicalCleanup();
                    return;
                }
            }
        }

        private void runPhysicalCleanup() {
            if (!physicalCleanupStarted.compareAndSet(false, true)) {
                awaitPhysicalCleanupDone();
                return;
            }
            try {
                closeChannelQuietly();
                cleanupTemp();
            } finally {
                store.removeActiveUpload(name, this);
                ACTIVE_TEMP_PATHS.remove(tempPath.toAbsolutePath().normalize());
                releaseTargetReservation();
                physicalCleanupDone.countDown();
            }
        }

        private void awaitPhysicalCleanupDone() {
            boolean interrupted = false;
            while (true) {
                try {
                    physicalCleanupDone.await();
                    break;
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void closeChannelQuietly() {
            try {
                closeChannel();
            } catch (final IOException | RuntimeException ignored) {
                // ignore
            }
        }

        private void cleanupTemp() {
            try {
                Files.deleteIfExists(tempPath);
            } catch (final IOException e) {
                logger.log(Level.WARNING, "Unable to remove temporary attachment upload", e);
            }
        }
    }

    public static final class DownloadHandle implements AutoCloseable {
        private final Path path;
        private final InputStream inputStream;
        private final long size;

        private DownloadHandle(final Path path, final InputStream inputStream, final long size) {
            this.path = path;
            this.inputStream = inputStream;
            this.size = size;
        }

        public Path path() {
            return path;
        }

        public InputStream inputStream() {
            return inputStream;
        }

        public long size() {
            return size;
        }

        @Override
        public void close() {
            try {
                inputStream.close();
            } catch (final IOException ignored) {
                // ignore
            }
        }
    }
}
