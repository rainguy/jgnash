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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import jgnash.engine.remote.RemoteCapability;
import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteProtocol;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.engine.remote.RemoteSecurityTestSupport;
import jgnash.engine.remote.RemoteSession;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AttachmentSecurityIntegrationTest {

    private static final String TEMP_PREFIX = ".jgnash-upload-";
    private static final String STAGING_DIR = ".jgnash-staging";

    private static RemoteSecurityTestSupport support;

    @TempDir
    static Path tempDir;

    private AttachmentTransferServer server;
    private RemoteLimits serverLimits;
    private Path attachmentRoot;
    private int port;

    @BeforeAll
    static void beforeAll() throws Exception {
        support = RemoteSecurityTestSupport.create(tempDir.resolve("security"));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stopServer();
            server = null;
        }
    }

    private static RemoteLimits storeLimits() {
        return RemoteLimits.builder()
                .maxAttachmentBytes(100)
                .maxAttachmentPathBytes(128)
                .build();
    }

    private void startAttachmentServer(final RemoteLimits limits, final String rootName) throws Exception {
        startAttachmentServer(limits, rootName, new AttachmentStore(tempDir.resolve(rootName), limits));
    }

    private void startAttachmentServer(final RemoteLimits limits, final String rootName,
                                       final AttachmentStore store) throws Exception {
        startAttachmentServer(limits, rootName, store, 2, 64);
    }

    private void startAttachmentServer(final RemoteLimits limits, final String rootName,
                                       final AttachmentStore store,
                                       final int cleanupThreads, final int maxCleanupQueue) throws Exception {
        startAttachmentServer(limits, rootName, store, cleanupThreads, maxCleanupQueue, 30_000L);
    }

    private void startAttachmentServer(final RemoteLimits limits, final String rootName,
                                       final AttachmentStore store,
                                       final int cleanupThreads, final int maxCleanupQueue,
                                       final long sessionDrainTimeoutMillis) throws Exception {
        serverLimits = limits;
        attachmentRoot = tempDir.resolve(rootName);
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(limits, support.attachmentPolicy()));
        port = RemoteSecurityTestSupport.freePort();
        server = new AttachmentTransferServer(port, serverSecurity,
                new jgnash.engine.remote.RemoteConnectionLimiter(limits), store,
                cleanupThreads, maxCleanupQueue, sessionDrainTimeoutMillis);
        assertTrue(server.startServer());
    }

    private int trackedSessionExecutors() throws Exception {
        final Field field = AttachmentTransferServer.class.getDeclaredField("sessionExecutors");
        field.setAccessible(true);
        return ((Set<?>) field.get(server)).size();
    }

    private static int trackedSessionExecutors(final AttachmentTransferServer target) throws Exception {
        final Field field = AttachmentTransferServer.class.getDeclaredField("sessionExecutors");
        field.setAccessible(true);
        return ((Set<?>) field.get(target)).size();
    }

    private int availableWorkerPermits() throws Exception {
        return availableWorkerPermits(server);
    }

    private static int availableWorkerPermits(final AttachmentTransferServer target) throws Exception {
        final Field field = AttachmentTransferServer.class.getDeclaredField("workerPermits");
        field.setAccessible(true);
        return ((Semaphore) field.get(target)).availablePermits();
    }

    private RemoteSecurityContext clientSecurity(final RemoteSecurityTestSupport.Identity identity,
                                                 final RemoteLimits limits) throws Exception {
        return RemoteSecurityContext.client(support.clientConfig(identity, limits));
    }

    private static Path createStore(final String name, final RemoteLimits limits) throws Exception {
        return new AttachmentStore(tempDir.resolve(name), limits).ensureRoot();
    }

    private static Path stagingOf(final Path root) {
        return root.resolve(STAGING_DIR);
    }

    private static void assertNoTempFiles(final Path root) throws IOException {
        assertFalse(hasTempFiles(root), "temporary upload files must be cleaned");
    }

    private static void awaitRootRuntimeEvicted(final AttachmentStore store) {
        await().atMost(5, TimeUnit.SECONDS)
                .until(() -> !AttachmentTransferServer.hasRootRuntime(store));
    }

    private static void awaitNoTempFiles(final Path root) throws Exception {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (!hasTempFiles(root)) {
                return;
            }
            Thread.sleep(50L);
        }
        assertFalse(hasTempFiles(root), "temporary upload files must be cleaned after disconnect");
    }

    private static boolean hasTempFiles(final Path root) throws IOException {
        final Path staging = stagingOf(root);
        if (!Files.isDirectory(staging)) {
            return false;
        }
        try (Stream<Path> stream = Files.list(staging)) {
            return stream.anyMatch(path -> path.getFileName().toString().startsWith(TEMP_PREFIX));
        }
    }

    @Test
    void fileNameValidationRejectsTraversalAndUnsafeCharacters() throws Exception {
        AttachmentStore.validateFileName("statement.pdf", 128);
        AttachmentStore.validateFileName("Report 2026-01.txt", 128);

        final String[] invalid = {
                null, "", ".", "..", "../escape.txt", "dir/file.txt", "dir\\file.txt", "C:evil.txt",
                "evil\u0000name", "bad\nname", ".jgnash-upload-abc.tmp", "/absolute.txt",
                "a".repeat(256), STAGING_DIR, "r\u00e9sum\u00e9.pdf", "caf\u00e9.txt",
                "cafe\u0301.txt", "CON", "NUL.txt", "trailing.", "trailing ", " leading.txt",
                "tilde~1.txt"
        };
        for (final String name : invalid) {
            assertThrows(IOException.class, () -> AttachmentStore.validateFileName(name, 128),
                    "must reject: " + name);
        }
        assertThrows(IOException.class,
                () -> AttachmentStore.validateFileName("a".repeat(129), 128));
    }

    @Test
    void storeRootAndUploadsUseOwnerOnlyPermissionsAndAtomicFinalization() throws Exception {
        final RemoteLimits limits = storeLimits();
        final Path root = createStore("owner-root", limits);
        final AttachmentStore store = new AttachmentStore(root, limits);
        final Path realRoot = store.ensureRoot();
        assertEquals(root.toRealPath(), realRoot);

        final boolean posix = Files.getFileStore(realRoot)
                .supportsFileAttributeView(PosixFileAttributeView.class);
        if (posix) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(realRoot)));
        }

        final AttachmentStore.UploadHandle handle = store.openUpload("file.txt", 5);
        handle.write("hello".getBytes(StandardCharsets.UTF_8));
        final Path target = handle.finish();
        assertEquals(realRoot.resolve("file.txt"), target);
        assertEquals("hello", Files.readString(target));
        if (posix) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
        }
        assertNoTempFiles(realRoot);

        try (AttachmentStore.DownloadHandle download = store.openDownload("file.txt")) {
            assertEquals(5L, download.size());
            assertEquals("hello", new String(download.inputStream().readAllBytes(), StandardCharsets.UTF_8));
        }

        assertTrue(store.delete("file.txt"));
        assertFalse(store.delete("file.txt"));
        assertFalse(Files.exists(target));

        final AttachmentStore.UploadHandle mismatch = store.openUpload("mismatch.txt", 5);
        mismatch.write("abc".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, mismatch::finish);
        assertFalse(Files.exists(realRoot.resolve("mismatch.txt")));
        assertNoTempFiles(realRoot);

        final AttachmentStore.UploadHandle aborted = store.openUpload("aborted.txt", 5);
        aborted.write("ab".getBytes(StandardCharsets.UTF_8));
        aborted.abort();
        assertFalse(Files.exists(realRoot.resolve("aborted.txt")));
        assertNoTempFiles(realRoot);

        final AttachmentStore.UploadHandle gateRejected = store.openUpload("cancelled.txt", 5);
        gateRejected.write("hello".getBytes(StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> gateRejected.finish(() -> false));
        assertFalse(Files.exists(realRoot.resolve("cancelled.txt")),
                "cancelled finalization must not publish its target");
        assertThrows(IOException.class, () -> gateRejected.write("x".getBytes(StandardCharsets.UTF_8)));
        assertNoTempFiles(realRoot);

        final AttachmentStore.UploadHandle overflow = store.openUpload("overflow.txt", 2);
        assertThrows(IOException.class, () -> overflow.write("abc".getBytes(StandardCharsets.UTF_8)));
        overflow.abort();
        assertNoTempFiles(realRoot);

        assertThrows(IOException.class, () -> store.openUpload("too-big.txt", 101));
    }

    @Test
    void concurrentUploadSameNameIsRejectedUntilFirstEnds() throws Exception {
        final RemoteLimits limits = storeLimits();
        final Path root = createStore("concurrent-root", limits);
        final AttachmentStore store = new AttachmentStore(root, limits);

        final AttachmentStore.UploadHandle first = store.openUpload("same.txt", 1);
        assertThrows(IOException.class, () -> store.openUpload("same.txt", 1));
        first.abort();

        final AttachmentStore.UploadHandle second = store.openUpload("same.txt", 1);
        second.write(new byte[]{'x'});
        second.finish();
        assertEquals("x", Files.readString(root.resolve("same.txt")));
        assertNoTempFiles(root);
    }

    @Test
    void symlinksAndNonRegularTargetsAreRejected() throws Exception {
        final RemoteLimits limits = storeLimits();
        final Path root = createStore("links-root", limits);
        final AttachmentStore store = new AttachmentStore(root, limits);
        final Path outside = tempDir.resolve("outside.txt");
        Files.writeString(outside, "outside");

        boolean symlinkSupported = true;
        try {
            Files.createSymbolicLink(root.resolve("link.txt"), outside);
        } catch (final UnsupportedOperationException | IOException | SecurityException e) {
            symlinkSupported = false;
        }
        if (symlinkSupported) {
            assertThrows(IOException.class, () -> store.openDownload("link.txt"));
            assertThrows(IOException.class, () -> store.delete("link.txt"));
            assertThrows(IOException.class, () -> store.openUpload("link.txt", 1));
            assertEquals("outside", Files.readString(outside));

            final Path linkRoot = tempDir.resolve("root-link");
            Files.createSymbolicLink(linkRoot, root);
            assertThrows(IOException.class, () -> new AttachmentStore(linkRoot, limits).ensureRoot());
        }

        Files.createDirectory(root.resolve("folder"));
        assertThrows(IOException.class, () -> store.openDownload("folder"));
        assertThrows(IOException.class, () -> store.delete("folder"));
        assertThrows(IOException.class, () -> store.openUpload("folder", 1));
        assertTrue(Files.isDirectory(root.resolve("folder")));
        assertNoTempFiles(root);
    }

    private final class RawAttachmentSession implements AutoCloseable {
        private final RemoteSecurityTestSupport.RawTlsClient raw;
        private final String sessionId;
        private long sequence;

        private RawAttachmentSession(final RemoteSecurityTestSupport.Identity identity) throws Exception {
            this(identity, 0);
        }

        private RawAttachmentSession(final RemoteSecurityTestSupport.Identity identity,
                                     final int receiveBufferSize) throws Exception {
            Thread.sleep(10L);
            raw = new RemoteSecurityTestSupport.RawTlsClient("localhost", port,
                    support.sslContext(identity, support.clientTrustStore, "TLSv1.3"), "TLSv1.3",
                    receiveBufferSize);
            raw.send(RemoteProtocol.encodeHello(RemoteChannel.ATTACHMENT, RemoteProtocol.newToken()));
            final String welcome = raw.readLine();
            assertNotNull(welcome);
            sessionId = RemoteProtocol.parseWelcome(welcome).sessionId();
        }

        private void send(final String opcode, final String payload) throws Exception {
            sequence++;
            raw.send(RemoteProtocol.encodeFrame(new RemoteFrame('C', RemoteChannel.ATTACHMENT, sessionId,
                    sequence, opcode, RemoteProtocol.payloadUtf8(payload)), serverLimits.maxMessageBytes()));
        }

        private RemoteFrame readFrame() throws Exception {
            final String line = raw.readLine();
            assertNotNull(line, "expected a server frame");
            return RemoteProtocol.decodeFrame(line, serverLimits.maxFrameBytes(), serverLimits.maxMessageBytes());
        }

        private String readPayload(final String expectedOpcode) throws Exception {
            final RemoteFrame frame = readFrame();
            assertEquals(expectedOpcode, frame.opcode());
            return RemoteProtocol.decodeUtf8(frame.payload(), serverLimits.maxMessageBytes());
        }

        @Override
        public void close() {
            raw.close();
        }
    }

    @Test
    void secureClientManagerRoundTripUploadDownloadAndDelete() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-roundtrip");

        final Path source = tempDir.resolve("wire.txt");
        Files.writeString(source, "wire-content");

        final DistributedAttachmentManager manager = new DistributedAttachmentManager("localhost", port,
                clientSecurity(support.fullClient, limits));
        try {
            assertTrue(manager.connectToServer());
            assertTrue(manager.addAttachment(source, true));

            final Path serverFile = attachmentRoot.resolve("wire.txt");
            assertTrue(Files.exists(serverFile));
            assertEquals("wire-content", Files.readString(serverFile));
            if (Files.getFileStore(attachmentRoot).supportsFileAttributeView(PosixFileAttributeView.class)) {
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(serverFile)));
            }
            awaitNoTempFiles(attachmentRoot);

            final Path cachedUpload = manager.getAttachment("wire.txt").get(5, TimeUnit.SECONDS);
            assertNotNull(cachedUpload);
            assertEquals("wire-content", Files.readString(cachedUpload));

            // Download a file that only exists on the server side
            final Path serverOnly = attachmentRoot.resolve("download.txt");
            Files.writeString(serverOnly, "from-server");
            final Future<Path> future = manager.getAttachment("download.txt");
            final Path cached = future.get(5, TimeUnit.SECONDS);
            assertNotNull(cached);
            assertEquals("from-server", Files.readString(cached));
            assertNotEquals(serverOnly, cached);
            if (Files.getFileStore(cached).supportsFileAttributeView(PosixFileAttributeView.class)) {
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(cached)));
            }

            assertTrue(manager.removeAttachment("wire.txt"));
            assertFalse(Files.exists(serverFile));
            assertFalse(Files.exists(cachedUpload));
            assertNull(manager.getAttachment("wire.txt").get(5, TimeUnit.SECONDS));

            assertTrue(manager.removeAttachment("download.txt"));
            assertFalse(Files.exists(serverOnly));
            assertFalse(Files.exists(cached));
            assertNull(manager.getAttachment("download.txt").get(5, TimeUnit.SECONDS));
        } finally {
            manager.disconnectFromServer();
        }
    }

    @Test
    void productionClientStreamsLargeUploadAndDownloadByteExact() throws Exception {
        final int size = 8 * 1024 * 1024;
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(16L * 1024 * 1024)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-large-production");

        final byte[] uploadData = new byte[size];
        for (int i = 0; i < size; i++) {
            uploadData[i] = (byte) (i * 31 + 7);
        }
        final Path source = tempDir.resolve("large-production.bin");
        Files.write(source, uploadData);

        final DistributedAttachmentManager manager = new DistributedAttachmentManager("localhost", port,
                clientSecurity(support.fullClient, limits));
        try {
            assertTrue(manager.connectToServer());
            assertTrue(manager.addAttachment(source, true));
            assertArrayEquals(uploadData, Files.readAllBytes(attachmentRoot.resolve("large-production.bin")),
                    "large upload through the production client must match byte-for-byte");
            final Path cachedUpload = manager.getAttachment("large-production.bin").get(10, TimeUnit.SECONDS);
            assertNotNull(cachedUpload);
            assertArrayEquals(uploadData, Files.readAllBytes(cachedUpload));

            final byte[] downloadData = new byte[size];
            for (int i = 0; i < size; i++) {
                downloadData[i] = (byte) (i * 17 + 3);
            }
            final Path serverOnly = attachmentRoot.resolve("large-download.bin");
            Files.write(serverOnly, downloadData);
            final Path downloaded = manager.getAttachment("large-download.bin").get(15, TimeUnit.SECONDS);
            assertNotNull(downloaded);
            assertArrayEquals(downloadData, Files.readAllBytes(downloaded),
                    "large download through the production client must match byte-for-byte");
            awaitNoTempFiles(attachmentRoot);
        } finally {
            manager.disconnectFromServer();
        }
    }

    @Test
    void failedFinalizationKeepsCleanupSlotAndNameUntilStalledCloseSettles() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(400)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-failed-finalize-stall"), limits, false);
        store.stallCloseOnce.set(true);
        startAttachmentServer(limits, "wire-failed-finalize-stall", store, 1, 1);

        try {
            try (RawAttachmentSession session = new RawAttachmentSession(support.fullClient)) {
                session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                        "req-1 " + RemoteProtocol.encodeBase64Url("failed-finalize.bin") + " 10");
                final String ready = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY);
                final String transferId = ready.split(" ")[1];
                session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK, transferId + " "
                        + Base64.getEncoder().encodeToString(new byte[]{1, 2, 3, 4}));
                session.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
                assertTrue(store.closeEntered.await(5, TimeUnit.SECONDS),
                        "failed finalization must enter close cleanup");
                assertEquals(transferId + " ERROR",
                        session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE));
                await().atMost(5, TimeUnit.SECONDS).until(() -> server.pendingCleanups() == 1);
                assertEquals(1, availableCleanupSlots(),
                        "cleanup slot must stay held until the stalled close and temp cleanup settle");
                assertFalse(store.uploads().get(0).isChannelClosed(),
                        "upload channel must remain open while close is stalled");
                assertThrows(IOException.class, () -> store.openUpload("failed-finalize.bin", 10),
                        "name registration must remain until physical cleanup settles");
            } finally {
                store.releaseClose.countDown();
            }
            await().atMost(5, TimeUnit.SECONDS).until(() -> server.pendingCleanups() == 0);
            assertEquals(2, availableCleanupSlots());
            assertTrue(store.uploads().get(0).isChannelClosed());
            assertNoTempFiles(attachmentRoot);
            final AttachmentStore.UploadHandle reuse = store.openUpload("failed-finalize.bin", 10);
            reuse.abort();
            assertNoTempFiles(attachmentRoot);
        } finally {
            store.releaseClose.countDown();
        }
    }

    @Test
    void shutdownWaitsForCommittedFinalizerBeforeSweepingStagingFile() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-shutdown-committed-move"), limits);
        store.stallMoveOnce.set(true);
        startAttachmentServer(limits, "wire-shutdown-committed-move", store);

        try (RawAttachmentSession session = new RawAttachmentSession(support.fullClient)) {
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("shutdown-move.bin") + " 4");
            final String ready = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY);
            final String transferId = ready.split(" ")[1];
            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK, transferId + " "
                    + Base64.getEncoder().encodeToString("data".getBytes(StandardCharsets.UTF_8)));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.moveEntered.getCount() == 0);
            final Path staged = onlyTempFile();
            assertTrue(Files.exists(staged), "staging file must exist while the move is held");

            final AttachmentTransferServer stopping = server;
            server = null;
            final CountDownLatch stopped = new CountDownLatch(1);
            final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
            final Thread stopper = new Thread(() -> {
                try {
                    stopping.stopServer();
                } catch (final Throwable t) {
                    stopFailure.set(t);
                } finally {
                    stopped.countDown();
                }
            }, "attachment-shutdown-move-test");
            stopper.start();
            try {
                Thread.sleep(300L);
                assertTrue(Files.exists(staged),
                        "shutdown must not sweep a committed finalizer's staging file");
                assertEquals(1L, stopped.getCount(),
                        "stopServer must not report drained while the committed move is in progress");
                store.releaseMove.countDown();
                assertTrue(stopped.await(15, TimeUnit.SECONDS),
                        "stopServer must finish after the committed move settles");
                assertNull(stopFailure.get());
                assertEquals("data", Files.readString(attachmentRoot.resolve("shutdown-move.bin")));
                assertNoTempFiles(attachmentRoot);
            } finally {
                store.releaseMove.countDown();
            }
        }
    }

    @Test
    void shutdownDeadlineKeepsUnresolvedCommittedFinalizerStagingProtected() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-shutdown-deadline"), limits);
        store.ignoreMoveInterrupts.set(true);
        store.stallMoveOnce.set(true);
        startAttachmentServer(limits, "wire-shutdown-deadline", store, 2, 64, 200L);

        try (RawAttachmentSession session = new RawAttachmentSession(support.fullClient)) {
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("deadline-move.bin") + " 4");
            final String ready = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY);
            final String transferId = ready.split(" ")[1];
            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK, transferId + " "
                    + Base64.getEncoder().encodeToString("data".getBytes(StandardCharsets.UTF_8)));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.moveEntered.getCount() == 0);
            final Path staged = onlyTempFile();

            final AttachmentTransferServer stopping = server;
            server = null;
            final CountDownLatch stopped = new CountDownLatch(1);
            final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
            final Thread stopper = new Thread(() -> {
                try {
                    stopping.stopServer();
                } catch (final Throwable t) {
                    stopFailure.set(t);
                } finally {
                    stopped.countDown();
                }
            }, "attachment-shutdown-deadline-test");
            stopper.start();
            assertTrue(stopped.await(5, TimeUnit.SECONDS),
                    "shutdown must respect its bounded session drain deadline");
            assertNull(stopFailure.get());
            assertTrue(Files.exists(staged),
                    "shutdown deadline must not sweep an unresolved committed finalizer's staging file");
            assertFalse(Files.exists(attachmentRoot.resolve("deadline-move.bin")));
            assertEquals(1, trackedSessionExecutors(stopping),
                    "unresolved finalizer executor must remain tracked until actual termination");
            store.cleanupTemporaryFiles();
            new AttachmentStore(attachmentRoot, storeLimits()).cleanupTemporaryFiles();
            assertTrue(Files.exists(staged),
                    "a stale/startup sweep must protect staging files of unresolved finalizers");
            final AttachmentStore reopened = new AttachmentStore(attachmentRoot, storeLimits());
            assertThrows(IOException.class, () -> reopened.openUpload("deadline-move.bin", 4),
                    "a new store must not admit the reserved target before the old finalizer settles");

            store.releaseMove.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(
                    () -> Files.exists(attachmentRoot.resolve("deadline-move.bin")));
            assertEquals("data", Files.readString(attachmentRoot.resolve("deadline-move.bin")));
            await().atMost(5, TimeUnit.SECONDS).until(() -> trackedSessionExecutors(stopping) == 0);
            assertNoTempFiles(attachmentRoot);
            final AttachmentStore.UploadHandle later =
                    new AttachmentStore(attachmentRoot, storeLimits()).openUpload("deadline-move.bin", 4);
            later.abort();
            assertNoTempFiles(attachmentRoot);
        } finally {
            store.releaseMove.countDown();
        }
    }

    @Test
    void interruptedShutdownKeepsUnresolvedCommittedFinalizerStagingProtected() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-shutdown-interrupt"), limits);
        store.ignoreMoveInterrupts.set(true);
        store.stallMoveOnce.set(true);
        startAttachmentServer(limits, "wire-shutdown-interrupt", store);

        try (RawAttachmentSession session = new RawAttachmentSession(support.fullClient)) {
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("interrupt-move.bin") + " 4");
            final String ready = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY);
            final String transferId = ready.split(" ")[1];
            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK, transferId + " "
                    + Base64.getEncoder().encodeToString("data".getBytes(StandardCharsets.UTF_8)));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.moveEntered.getCount() == 0);
            final Path staged = onlyTempFile();

            final AttachmentTransferServer stopping = server;
            server = null;
            final CountDownLatch stopped = new CountDownLatch(1);
            final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
            final Thread stopper = new Thread(() -> {
                try {
                    stopping.stopServer();
                } catch (final Throwable t) {
                    stopFailure.set(t);
                } finally {
                    stopped.countDown();
                }
            }, "attachment-shutdown-interrupt-test");
            stopper.start();
            Thread.sleep(500L);
            stopper.interrupt();
            assertTrue(stopped.await(5, TimeUnit.SECONDS),
                    "interrupted shutdown must stop waiting without sweeping unresolved staging");
            assertNull(stopFailure.get());
            assertTrue(Files.exists(staged),
                    "interrupted shutdown must not sweep an unresolved committed finalizer's staging file");
            assertFalse(Files.exists(attachmentRoot.resolve("interrupt-move.bin")));
            assertEquals(1, trackedSessionExecutors(stopping),
                    "interrupted drain must keep the unresolved executor tracked");
            store.cleanupTemporaryFiles();
            new AttachmentStore(attachmentRoot, storeLimits()).cleanupTemporaryFiles();
            assertTrue(Files.exists(staged));

            store.releaseMove.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(
                    () -> Files.exists(attachmentRoot.resolve("interrupt-move.bin")));
            await().atMost(5, TimeUnit.SECONDS).until(() -> trackedSessionExecutors(stopping) == 0);
            assertNoTempFiles(attachmentRoot);
        } finally {
            store.releaseMove.countDown();
        }
    }

    @Test
    void closedSessionsDeregisterAttachmentExecutors() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-executor-tracking");

        for (int i = 0; i < 5; i++) {
            try (RawAttachmentSession ignored = new RawAttachmentSession(support.fullClient)) {
                await().atMost(5, TimeUnit.SECONDS).until(() -> trackedSessionExecutors() >= 1);
            }
            await().atMost(5, TimeUnit.SECONDS).until(() -> trackedSessionExecutors() == 0);
        }
    }

    @Test
    void queuedSessionRequestsAreDiscardedOnClose() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-discard-queued"), limits);
        store.stallMoveOnce.set(true);
        startAttachmentServer(limits, "wire-discard-queued", store);
        Files.writeString(attachmentRoot.resolve("keep.txt"), "keep");

        final RawAttachmentSession session = new RawAttachmentSession(support.fullClient);
        try {
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("queued-move.bin") + " 4");
            final String ready = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY);
            final String transferId = ready.split(" ")[1];
            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK, transferId + " "
                    + Base64.getEncoder().encodeToString("data".getBytes(StandardCharsets.UTF_8)));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.moveEntered.getCount() == 0);
            session.send(RemoteOpcodes.ATTACH_DELETE,
                    "req-2 " + RemoteProtocol.encodeBase64Url("keep.txt"));
            Thread.sleep(100L);
            session.close();
            await().atMost(5, TimeUnit.SECONDS).until(() -> delegates().isEmpty());
            store.releaseMove.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> trackedSessionExecutors() == 0);
            assertTrue(Files.exists(attachmentRoot.resolve("keep.txt")),
                    "unstarted delete queued on a closed session must not execute");
            assertEquals("data", Files.readString(attachmentRoot.resolve("queued-move.bin")));
        } finally {
            store.releaseMove.countDown();
            session.close();
        }
    }

    @Test
    void newStoreCannotAdmitReservedTargetUntilOldHandleSettles() throws Exception {
        final Path root = tempDir.resolve("store-cross-target");
        final AttachmentStore firstStore = new AttachmentStore(root, storeLimits());
        final AttachmentStore secondStore = new AttachmentStore(root, storeLimits());
        final AttachmentStore.UploadHandle first = firstStore.openUpload("shared-target.bin", 4);
        assertThrows(IOException.class, () -> secondStore.openUpload("shared-target.bin", 4),
                "cross-store uploads must not share a reserved target name");
        first.abort();
        final AttachmentStore.UploadHandle second = secondStore.openUpload("shared-target.bin", 4);
        second.abort();
    }

    @Test
    void stagingPathIsProtectedBeforeUploadHandleConstruction() throws Exception {
        final Path root = tempDir.resolve("store-temp-prereserve");
        final AttachmentStore store = new AttachmentStore(root, storeLimits()) {
            @Override
            protected UploadHandle createUploadHandle(final String name, final Path tempPath,
                                                      final FileChannel channel, final long declaredSize) {
                cleanupTemporaryFiles();
                assertTrue(Files.exists(tempPath),
                        "cleanup must not remove a staging path before the handle is constructed");
                return super.createUploadHandle(name, tempPath, channel, declaredSize);
            }
        };
        final AttachmentStore.UploadHandle handle = store.openUpload("prereserved.bin", 4);
        handle.abort();
        assertNoTempFiles(root);
    }

    @Test
    void workerPermitsBoundLiveFilesystemWorkAfterSocketDisconnect() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxConnectionsTotal(1)
                .maxConnectionsPerChannel(1)
                .maxConnectionsPerIp(1)
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-worker-bound"), limits);
        store.stallDeleteOnce.set(true);
        startAttachmentServer(limits, "wire-worker-bound", store);
        Files.writeString(attachmentRoot.resolve("stalled-delete.txt"), "content");

        final RawAttachmentSession first = new RawAttachmentSession(support.fullClient);
        try {
            first.send(RemoteOpcodes.ATTACH_DELETE,
                    "req-1 " + RemoteProtocol.encodeBase64Url("stalled-delete.txt"));
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.deleteEntered.getCount() == 0);
            first.close();
            Thread.sleep(200L);
            assertEquals(1, trackedSessionExecutors(),
                    "the disconnected session's worker stays tracked while filesystem work is blocked");
            assertEquals(0, availableWorkerPermits(),
                    "live worker permits must remain held until the blocked operation terminates");
            try (RawAttachmentSession second = new RawAttachmentSession(support.fullClient)) {
                await().atMost(5, TimeUnit.SECONDS).until(() -> second.raw.isClosedByPeer());
            }
        } finally {
            store.releaseDelete.countDown();
            first.close();
        }
        await().atMost(5, TimeUnit.SECONDS).until(() -> trackedSessionExecutors() == 0);
        await().atMost(5, TimeUnit.SECONDS).until(() -> availableWorkerPermits() == 1);
        assertFalse(Files.exists(attachmentRoot.resolve("stalled-delete.txt")));
    }

    @Test
    void shutdownUsesOneAbsoluteSessionDrainDeadline() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxConnectionsTotal(8)
                .maxConnectionsPerChannel(8)
                .maxConnectionsPerIp(8)
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(3)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-absolute-drain"), limits);
        store.stallAllMoves.set(true);
        store.ignoreMoveInterrupts.set(true);
        startAttachmentServer(limits, "wire-absolute-drain", store, 2, 64, 1200L);

        final RawAttachmentSession[] sessions = new RawAttachmentSession[3];
        try {
            for (int i = 0; i < sessions.length; i++) {
                sessions[i] = new RawAttachmentSession(support.fullClient);
                final String name = "drain-" + i + ".bin";
                sessions[i].send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                        "req-1 " + RemoteProtocol.encodeBase64Url(name) + " 4");
                final String ready = sessions[i].readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY);
                final String transferId = ready.split(" ")[1];
                sessions[i].send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK, transferId + " "
                        + Base64.getEncoder().encodeToString("data".getBytes(StandardCharsets.UTF_8)));
                sessions[i].send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            }
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.multiMoveEntered.getCount() == 0);
            final AttachmentTransferServer stopping = server;
            server = null;
            final CountDownLatch stopped = new CountDownLatch(1);
            final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
            final long start = System.nanoTime();
            final Thread stopper = new Thread(() -> {
                try {
                    stopping.stopServer();
                } catch (final Throwable t) {
                    stopFailure.set(t);
                } finally {
                    stopped.countDown();
                }
            }, "attachment-absolute-drain-test");
            stopper.start();
            assertTrue(stopped.await(5, TimeUnit.SECONDS),
                    "shutdown must not wait a fresh deadline per unresolved worker");
            final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertNull(stopFailure.get());
            assertTrue(elapsedMillis < 2500L,
                    "shutdown must enforce one absolute drain deadline across executors, took " + elapsedMillis);
            assertEquals(3, trackedSessionExecutors(stopping));
            store.releaseMove.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> trackedSessionExecutors(stopping) == 0);
            for (int i = 0; i < sessions.length; i++) {
                assertTrue(Files.exists(attachmentRoot.resolve("drain-" + i + ".bin")));
            }
            assertNoTempFiles(attachmentRoot);
        } finally {
            store.releaseMove.countDown();
            for (final RawAttachmentSession session : sessions) {
                if (session != null) {
                    session.close();
                }
            }
        }
    }

    @Test
    void attachmentsReserveFilesystemEquivalentTargetNames() throws Exception {
        final Path root = tempDir.resolve("store-fs-alias");
        final AttachmentStore portable = new AttachmentStore(root, storeLimits());
        final Path created = portable.ensureRoot();
        assertTrue(Files.isDirectory(stagingOf(created)),
                "the attachment store must maintain a private non-addressable staging directory");
        if (Files.getFileStore(created).supportsFileAttributeView(PosixFileAttributeView.class)) {
            assertEquals("rwx------",
                    PosixFilePermissions.toString(Files.getPosixFilePermissions(stagingOf(created))));
        }
        final AttachmentStore peer = new AttachmentStore(root, storeLimits());
        peer.ensureRoot();
        final AttachmentStore.UploadHandle report = portable.openUpload("Cafe.txt", 4);
        assertThrows(IOException.class, () -> portable.openUpload("cafe.txt", 4),
                "case-equivalent names must share one reserved target identity");
        assertThrows(IOException.class, () -> peer.openUpload("CAFE.TXT", 4),
                "filesystem-equivalent target reservations must be shared across stores");
        report.abort();
        final AttachmentStore.UploadHandle reopened = peer.openUpload("cafe.txt", 4);
        reopened.abort();

        final String[] refused = {
                STAGING_DIR, "caf\u00e9.txt", "cafe\u0301.txt", "CON", "nul.txt", "trailing.", "tild~1.txt"
        };
        for (final String name : refused) {
            assertThrows(IOException.class, () -> portable.openUpload(name, 4),
                    "portable attachment namespace must reject: " + name);
        }
    }

    @Test
    void deletionReservesTargetForUploadsUntilUnlinkCompletes() throws Exception {
        final Path root = tempDir.resolve("store-delete-reserve");
        final CountDownLatch deleteEntered = new CountDownLatch(1);
        final CountDownLatch releaseDelete = new CountDownLatch(1);
        final AttachmentStore store = new AttachmentStore(root, storeLimits()) {
            @Override
            protected boolean isCaseInsensitiveFileSystem(final Path probeRoot) {
                return true;
            }

            @Override
            protected void deleteTarget(final Path target) throws IOException {
                deleteEntered.countDown();
                try {
                    if (!releaseDelete.await(15, TimeUnit.SECONDS)) {
                        throw new IOException("Timed out waiting to release stalled deleteTarget");
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while stalled in deleteTarget", e);
                }
                super.deleteTarget(target);
            }
        };
        final Path created = store.ensureRoot();
        Files.writeString(created.resolve("Delete.Bin"), "data");
        final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            final Future<Boolean> deletion = executor.submit(() -> store.delete("Delete.Bin"));
            assertTrue(deleteEntered.await(5, TimeUnit.SECONDS));
            assertThrows(IOException.class, () -> store.openUpload("Delete.Bin", 4),
                    "upload must not take ownership of a target being deleted");
            assertThrows(IOException.class, () -> store.openUpload("delete.bin", 4),
                    "case-equivalent upload must not race an in-progress deletion");
            releaseDelete.countDown();
            assertTrue(deletion.get(5, TimeUnit.SECONDS));
            assertFalse(Files.exists(created.resolve("Delete.Bin")));
            final AttachmentStore.UploadHandle handle = store.openUpload("Delete.Bin", 4);
            handle.abort();
        } finally {
            releaseDelete.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void attachmentRootRuntimePermitsAreSharedAcrossRestartsAndCapacityMismatchRejected() throws Exception {
        final String rootName = "wire-root-runtime";
        final RemoteLimits base = RemoteLimits.builder()
                .maxConnectionsTotal(1)
                .maxConnectionsPerChannel(1)
                .maxConnectionsPerIp(1)
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60_000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store = new StallingAttachmentStore(tempDir.resolve(rootName), base);
        store.stallDeleteOnce.set(true);
        store.ignoreDeleteInterrupts.set(true);
        startAttachmentServer(base, rootName, store, 2, 64, 200L);
        final AttachmentTransferServer oldServer = server;
        Files.writeString(attachmentRoot.resolve("stalled-delete.txt"), "content");
        final RawAttachmentSession stalledSession = new RawAttachmentSession(support.fullClient);
        try {
            stalledSession.send(RemoteOpcodes.ATTACH_DELETE,
                    "req-1 " + RemoteProtocol.encodeBase64Url("stalled-delete.txt"));
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.deleteEntered.getCount() == 0);
            oldServer.stopServer();
            server = null;

            startAttachmentServer(base, rootName,
                    new AttachmentStore(tempDir.resolve(rootName), base), 2, 64, 200L);
            assertEquals(0, availableWorkerPermits(),
                    "restarted server must share worker permits retained by pre-restart root work");
            server.stopServer();
            server = null;

            final RemoteLimits wider = RemoteLimits.builder()
                    .maxConnectionsTotal(2)
                    .maxConnectionsPerChannel(2)
                    .maxConnectionsPerIp(2)
                    .maxAttachmentBytes(1024)
                    .maxConcurrentAttachmentTransfers(1)
                    .attachmentTransferTimeoutMillis(60_000)
                    .failedAuthBackoffBaseMillis(1)
                    .failedAuthBackoffMaxMillis(1)
                    .failedAuthBlockDurationMillis(1)
                    .build();
            final RemoteSecurityContext widerSecurity =
                    RemoteSecurityContext.server(support.serverConfig(wider, support.attachmentPolicy()));
            final AttachmentTransferServer mismatched = new AttachmentTransferServer(
                    RemoteSecurityTestSupport.freePort(), widerSecurity,
                    new jgnash.engine.remote.RemoteConnectionLimiter(wider),
                    new AttachmentStore(tempDir.resolve(rootName), wider), 2, 64, 200L);
            try {
                assertFalse(mismatched.startServer(),
                        "a different permit capacity must be rejected while prior root work is still live");
            } finally {
                mismatched.stopServer();
            }

            store.releaseDelete.countDown();
            stalledSession.close();
            await().atMost(5, TimeUnit.SECONDS).until(() -> {
                try {
                    return trackedSessionExecutors(oldServer) == 0;
                } catch (final Exception e) {
                    return false;
                }
            });
            awaitRootRuntimeEvicted(store);
            startAttachmentServer(wider, rootName,
                    new AttachmentStore(tempDir.resolve(rootName), wider), 2, 64, 200L);
            assertEquals(2, availableWorkerPermits(),
                    "an idle root runtime may be replaced with the new capacity");
        } finally {
            store.releaseDelete.countDown();
            stalledSession.close();
            if (server != null) {
                server.stopServer();
                server = null;
            }
        }
    }

    @Test
    void boundedStopLeavesStalledCleanupAccountedAndEvictsIdleRuntimeAfterCompletion() throws Exception {
        final String rootName = "wire-bounded-stop-cleanup";
        final RemoteLimits base = RemoteLimits.builder()
                .maxConnectionsTotal(1)
                .maxConnectionsPerChannel(1)
                .maxConnectionsPerIp(1)
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60_000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve(rootName), base, true);
        startAttachmentServer(base, rootName, store, 1, 1, 200L);
        final AttachmentTransferServer stopping = server;
        final RawAttachmentSession session = new RawAttachmentSession(support.fullClient);
        try {
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("bounded-stop.bin") + " 4");
            assertTrue(session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).startsWith("req-1 "));
            session.close();
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.cleanupCloseEntered.getCount() == 0);
            await().atMost(5, TimeUnit.SECONDS).until(() -> stopping.pendingCleanups() == 1);

            final CountDownLatch stopped = new CountDownLatch(1);
            final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
            final Thread stopper = new Thread(() -> {
                try {
                    stopping.stopServer();
                } catch (final Throwable t) {
                    stopFailure.set(t);
                } finally {
                    stopped.countDown();
                }
            }, "attachment-bounded-stop-test");
            stopper.start();
            assertTrue(stopped.await(5, TimeUnit.SECONDS),
                    "stopServer must respect its bounded cleanup drain deadline");
            assertNull(stopFailure.get());
            assertEquals(1, stopping.pendingCleanups(),
                    "abandoned cleanup must remain accounted after a bounded stop");
            final StallingUploadHandle handle = store.uploads().get(0);
            assertFalse(handle.isChannelClosed(),
                    "abandoned cleanup must continue asynchronously rather than run inline");
            server = null;

            store.releaseCleanupClose.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> stopping.pendingCleanups() == 0);
            assertTrue(handle.isChannelClosed());
            awaitNoTempFiles(tempDir.resolve(rootName));
            awaitRootRuntimeEvicted(store);

            final RemoteLimits wider = RemoteLimits.builder()
                    .maxConnectionsTotal(4)
                    .maxConnectionsPerChannel(4)
                    .maxConnectionsPerIp(4)
                    .maxAttachmentBytes(1024)
                    .maxConcurrentAttachmentTransfers(2)
                    .attachmentTransferTimeoutMillis(60_000)
                    .failedAuthBackoffBaseMillis(1)
                    .failedAuthBackoffMaxMillis(1)
                    .failedAuthBlockDurationMillis(1)
                    .build();
            startAttachmentServer(wider, rootName,
                    new AttachmentStore(tempDir.resolve(rootName), wider), 1, 1, 200L);
            try (RawAttachmentSession restarted = new RawAttachmentSession(support.fullClient)) {
                restarted.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                        "req-2 " + RemoteProtocol.encodeBase64Url("after-stop.bin") + " 4");
                assertTrue(restarted.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).startsWith("req-2 "),
                        "the idle root runtime must be evicted after its final permit is released");
            }
        } finally {
            store.releaseCleanupClose.countDown();
            session.close();
            if (server != null) {
                server.stopServer();
                server = null;
            }
        }
    }

    @Test
    void attachmentWorkerOverloadDoesNotChargeAuthenticationBackoff() throws Exception {
        final String rootName = "wire-overload-backoff";
        final RemoteLimits limits = RemoteLimits.builder()
                .maxConnectionsTotal(1)
                .maxConnectionsPerChannel(1)
                .maxConnectionsPerIp(1)
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60_000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(60_000)
                .build();
        final StallingAttachmentStore store = new StallingAttachmentStore(tempDir.resolve(rootName), limits);
        store.stallDeleteOnce.set(true);
        startAttachmentServer(limits, rootName, store, 2, 64, 200L);
        final AttachmentTransferServer currentServer = server;
        Files.writeString(attachmentRoot.resolve("overload-delete.txt"), "content");
        final RawAttachmentSession stalled = new RawAttachmentSession(support.fullClient);
        try {
            stalled.send(RemoteOpcodes.ATTACH_DELETE,
                    "req-1 " + RemoteProtocol.encodeBase64Url("overload-delete.txt"));
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.deleteEntered.getCount() == 0);
            stalled.close();
            await().atMost(5, TimeUnit.SECONDS).until(() -> {
                try {
                    return trackedSessionExecutors() == 1 && availableWorkerPermits() == 0;
                } catch (final Exception e) {
                    return false;
                }
            });

            for (int attempt = 0; attempt < 10; attempt++) {
                try (RawAttachmentSession overloaded = new RawAttachmentSession(support.fullClient)) {
                    await().atMost(5, TimeUnit.SECONDS).until(() -> overloaded.raw.isClosedByPeer());
                } catch (final Exception expected) {
                    // A saturated end is rejected/closed; repeated overload must never trip auth backoff.
                }
            }

            store.releaseDelete.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> {
                try {
                    return trackedSessionExecutors(currentServer) == 0 && availableWorkerPermits() == 1;
                } catch (final Exception e) {
                    return false;
                }
            });
            try (RawAttachmentSession recovered = new RawAttachmentSession(support.fullClient)) {
                assertNotNull(recovered);
            }
        } finally {
            store.releaseDelete.countDown();
            stalled.close();
        }
    }

    private Path onlyTempFile() throws IOException {
        try (Stream<Path> stream = Files.list(stagingOf(attachmentRoot))) {
            return stream.filter(path -> path.getFileName().toString().startsWith(TEMP_PREFIX))
                    .findFirst().orElseThrow();
        }
    }

    @Test
    void shutdownDrainsDeferredCleanupAndRunsStagingSweepOffCallerThread() throws Exception {
        final String rootName = "wire-deferred-cleanup-sweep";
        final RemoteLimits limits = RemoteLimits.builder()
                .maxConnectionsTotal(1)
                .maxConnectionsPerChannel(1)
                .maxConnectionsPerIp(1)
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60_000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final BlockingSweepStore store = new BlockingSweepStore(tempDir.resolve(rootName), limits);
        startAttachmentServer(limits, rootName, store, 1, 1, 200L);
        final AttachmentTransferServer stopping = server;
        server = null;

        final CountDownLatch firstStarted = new CountDownLatch(1);
        final CountDownLatch releaseFirst = new CountDownLatch(1);
        final CountDownLatch deferredRan = new CountDownLatch(1);
        try {
            assertTrue(invokeSubmitCleanup(stopping, () -> {
                firstStarted.countDown();
                try {
                    releaseFirst.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            assertTrue(invokeSubmitCleanup(stopping, () -> {
                // queued behind the blocked cleanup task
            }));
            assertFalse(invokeSubmitCleanup(stopping, deferredRan::countDown),
                    "a saturated cleanup queue must defer the task for shutdown drain");
            assertEquals(3, stopping.pendingCleanups());

            store.blockSweep.set(true);
            final CountDownLatch stopped = new CountDownLatch(1);
            final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
            final Thread stopper = new Thread(() -> {
                try {
                    stopping.stopServer();
                } catch (final Throwable t) {
                    stopFailure.set(t);
                } finally {
                    stopped.countDown();
                }
            }, "attachment-deferred-sweep-stop");
            stopper.start();
            assertTrue(stopped.await(5, TimeUnit.SECONDS),
                    "shutdown must not block on a synchronous staging sweep");
            assertNull(stopFailure.get());
            assertTrue(store.sweepEntered.await(5, TimeUnit.SECONDS),
                    "the staging sweep must run asynchronously off the shutdown caller");
            assertTrue(deferredRan.await(5, TimeUnit.SECONDS),
                    "deferred cleanup must be drained to the overflow pool instead of stranded");
            assertTrue(AttachmentTransferServer.hasRootRuntime(store),
                    "the root runtime must stay accounted while the staging sweep is still running");

            final CountDownLatch postShutdownTask = new CountDownLatch(1);
            assertTrue(invokeSubmitCleanup(stopping, postShutdownTask::countDown),
                    "cleanup submitted after shutdown must go to the overflow pool");
            assertTrue(postShutdownTask.await(5, TimeUnit.SECONDS));

            releaseFirst.countDown();
            store.releaseSweep.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> stopping.pendingCleanups() == 0);
            awaitRootRuntimeEvicted(store);
        } finally {
            releaseFirst.countDown();
            store.releaseSweep.countDown();
        }
    }

    @Test
    void sameRootRestartSkipsDuplicateSweepWhileOriginalStagingSweepIsStalled() throws Exception {
        final String rootName = "wire-restart-stalled-sweep";
        final RemoteLimits limits = RemoteLimits.builder()
                .maxConnectionsTotal(1)
                .maxConnectionsPerChannel(1)
                .maxConnectionsPerIp(1)
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60_000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final BlockingSweepStore store = new BlockingSweepStore(tempDir.resolve(rootName), limits);
        startAttachmentServer(limits, rootName, store, 1, 1, 200L);
        final AttachmentTransferServer first = server;
        server = null;
        store.blockSweep.set(true);
        try {
            final CountDownLatch firstStopped = new CountDownLatch(1);
            final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
            final Thread stopper = new Thread(() -> {
                try {
                    first.stopServer();
                } catch (final Throwable t) {
                    stopFailure.set(t);
                } finally {
                    firstStopped.countDown();
                }
            }, "attachment-first-stalled-sweep-stop");
            stopper.start();
            assertTrue(firstStopped.await(5, TimeUnit.SECONDS),
                    "first shutdown must not block on the staging sweep");
            assertNull(stopFailure.get());
            assertTrue(store.sweepEntered.await(5, TimeUnit.SECONDS),
                    "first staging sweep must start asynchronously");
            final int sweepsBeforeRestart = store.sweepCalls.get();
            assertEquals(2, sweepsBeforeRestart,
                    "startup sweep and asynchronous shutdown sweep must be the only sweeps so far");
            assertTrue(AttachmentTransferServer.hasRootRuntime(store),
                    "root runtime must be retained while the staged sweep is stalled");

            final RemoteSecurityContext serverSecurity = RemoteSecurityContext.server(
                    support.serverConfig(limits, support.attachmentPolicy()));
            final int secondPort = RemoteSecurityTestSupport.freePort();
            final AttachmentTransferServer second = new AttachmentTransferServer(secondPort, serverSecurity,
                    new jgnash.engine.remote.RemoteConnectionLimiter(limits), store, 1, 1, 200L);
            server = second;
            final CountDownLatch secondStarted = new CountDownLatch(1);
            final AtomicReference<Throwable> startFailure = new AtomicReference<>();
            final Thread starter = new Thread(() -> {
                try {
                    if (!second.startServer()) {
                        throw new IllegalStateException("restart failed");
                    }
                } catch (final Throwable t) {
                    startFailure.set(t);
                } finally {
                    secondStarted.countDown();
                }
            }, "attachment-restart-during-stalled-sweep");
            starter.start();
            assertTrue(secondStarted.await(3, TimeUnit.SECONDS),
                    "same-root restart must not block on the stalled staging sweep");
            assertNull(startFailure.get(), "same-root restart must start cleanly");
            assertEquals(sweepsBeforeRestart, store.sweepCalls.get(),
                    "same-root restart must skip a duplicate sweep while the prior sweep is stalled");

            final CountDownLatch secondStopped = new CountDownLatch(1);
            final AtomicReference<Throwable> secondStopFailure = new AtomicReference<>();
            final Thread secondStopper = new Thread(() -> {
                try {
                    second.stopServer();
                } catch (final Throwable t) {
                    secondStopFailure.set(t);
                } finally {
                    secondStopped.countDown();
                }
            }, "attachment-second-stalled-sweep-stop");
            secondStopper.start();
            assertTrue(secondStopped.await(5, TimeUnit.SECONDS),
                    "second shutdown must not block while the first sweep is stalled");
            assertNull(secondStopFailure.get());
            assertEquals(sweepsBeforeRestart, store.sweepCalls.get(),
                    "second shutdown must coalesce its sweep request into the retained sweep");
            assertTrue(AttachmentTransferServer.hasRootRuntime(store),
                    "root runtime must stay retained until coalesced sweeps finish");

            store.releaseSweep.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> store.sweepCalls.get() > sweepsBeforeRestart);
            awaitRootRuntimeEvicted(store);
        } finally {
            store.releaseSweep.countDown();
        }
    }

    private static boolean invokeSubmitCleanup(final AttachmentTransferServer target, final Runnable task)
            throws Exception {
        final Method method = AttachmentTransferServer.class.getDeclaredMethod("submitCleanup", Runnable.class);
        method.setAccessible(true);
        return (boolean) method.invoke(target, task);
    }

    private static final class BlockingSweepStore extends AttachmentStore {
        private final AtomicBoolean blockSweep = new AtomicBoolean(false);
        private final CountDownLatch sweepEntered = new CountDownLatch(1);
        private final CountDownLatch releaseSweep = new CountDownLatch(1);
        private final AtomicInteger sweepCalls = new AtomicInteger();

        private BlockingSweepStore(final Path root, final RemoteLimits limits) {
            super(root, limits);
        }

        @Override
        public void cleanupTemporaryFiles() {
            sweepCalls.incrementAndGet();
            if (blockSweep.get()) {
                sweepEntered.countDown();
                try {
                    releaseSweep.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.cleanupTemporaryFiles();
        }
    }

    @Test
    void cleanupSaturationRejectsBeforeOpeningAndShutdownDrainsOutstandingCleanups() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-cleanup-saturation"), limits, true);
        startAttachmentServer(limits, "wire-cleanup-saturation", store, 1, 1);

        try (RawAttachmentSession first = new RawAttachmentSession(support.fullClient)) {
            first.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("slot-one.bin") + " 4");
            assertTrue(first.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).startsWith("req-1 "));
        }
        await().atMost(5, TimeUnit.SECONDS).until(() -> store.cleanupCloseEntered.getCount() == 0);

        try (RawAttachmentSession second = new RawAttachmentSession(support.fullClient)) {
            second.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-2 " + RemoteProtocol.encodeBase64Url("slot-two.bin") + " 4");
            assertTrue(second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).startsWith("req-2 "));
        }
        await().atMost(5, TimeUnit.SECONDS).until(() -> server.pendingCleanups() == 2);
        assertEquals(2, store.createdUploads.get());

        try (RawAttachmentSession third = new RawAttachmentSession(support.fullClient)) {
            third.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-3 " + RemoteProtocol.encodeBase64Url("slot-three.bin") + " 4");
            assertEquals("req-3 BUSY", third.readPayload(RemoteOpcodes.ATTACH_UPLOAD_ERROR));
        }
        assertEquals(2, store.createdUploads.get(),
                "saturated physical cleanup capacity must reject before opening a new handle");

        final AttachmentTransferServer stopping = server;
        server = null;
        final CountDownLatch stopReturned = new CountDownLatch(1);
        final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
        final Thread stopper = new Thread(() -> {
            try {
                stopping.stopServer();
            } catch (final Throwable t) {
                stopFailure.set(t);
            } finally {
                stopReturned.countDown();
            }
        }, "attachment-stop-test");
        stopper.start();
        Thread.sleep(200L);
        store.releaseCleanupClose.countDown();
        assertTrue(stopReturned.await(15, TimeUnit.SECONDS),
                "shutdown must drain outstanding attachment cleanups");
        assertNull(stopFailure.get());
        assertEquals(0, stopping.pendingCleanups());
        assertEquals(2, store.uploads().size());
        assertTrue(store.uploads().stream().allMatch(StallingUploadHandle::isChannelClosed),
                "shutdown drain must close every outstanding upload handle");
        assertNoTempFiles(attachmentRoot);

        final AttachmentStore.UploadHandle reuseTwo = store.openUpload("slot-two.bin", 4);
        reuseTwo.abort();
        final AttachmentStore.UploadHandle reuseOne = store.openUpload("slot-one.bin", 4);
        reuseOne.abort();
        assertNoTempFiles(attachmentRoot);
    }

    @Test
    void rawWireUploadDownloadDeleteAndDeleteSafetyChecks() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(100)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-raw");

        try (RawAttachmentSession session = new RawAttachmentSession(support.attachmentOnlyClient)) {
            final String name = "raw.txt";
            final byte[] data = "hello".getBytes(StandardCharsets.UTF_8);
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url(name) + " " + data.length);
            final String[] ready = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ");
            assertEquals(2, ready.length);
            assertEquals("req-1", ready[0]);
            final String transferId = ready[1];

            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    transferId + " " + Base64.getEncoder().encodeToString(data));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            assertEquals(transferId + " OK", session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE));
            assertEquals("hello", Files.readString(attachmentRoot.resolve(name)));
            awaitNoTempFiles(attachmentRoot);

            session.send(RemoteOpcodes.ATTACH_DOWNLOAD,
                    "req-2 " + RemoteProtocol.encodeBase64Url(name));
            assertEquals("req-2 5", session.readPayload(RemoteOpcodes.ATTACH_DOWNLOAD_BEGIN));
            final String chunk = session.readPayload(RemoteOpcodes.ATTACH_DOWNLOAD_CHUNK);
            final String[] chunkFields = chunk.split(" ");
            assertEquals(2, chunkFields.length);
            assertEquals("req-2", chunkFields[0]);
            assertEquals("hello", new String(Base64.getDecoder().decode(chunkFields[1]), StandardCharsets.UTF_8));
            assertEquals("req-2", session.readPayload(RemoteOpcodes.ATTACH_DOWNLOAD_END));

            session.send(RemoteOpcodes.ATTACH_DELETE,
                    "req-3 " + RemoteProtocol.encodeBase64Url(name));
            assertEquals("req-3 OK", session.readPayload(RemoteOpcodes.ATTACH_DELETE_DONE));
            assertFalse(Files.exists(attachmentRoot.resolve(name)));

            // Path traversal, oversize, and size mismatch are rejected without writing targets
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-4 " + RemoteProtocol.encodeBase64Url("../escape.txt") + " 4");
            final String[] traversal = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_ERROR).split(" ");
            assertEquals("req-4", traversal[0]);
            assertEquals("INVALID", traversal[1]);
            assertFalse(Files.exists(tempDir.resolve("escape.txt")));

            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-5 " + RemoteProtocol.encodeBase64Url("big.txt") + " " + (limits.maxAttachmentBytes() + 1));
            final String[] tooLarge = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_ERROR).split(" ");
            assertEquals("req-5", tooLarge[0]);
            assertEquals("TOO_LARGE", tooLarge[1]);

            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-6 " + RemoteProtocol.encodeBase64Url("mismatch.txt") + " 5");
            final String[] mismatchReady = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ");
            final String mismatchId = mismatchReady[1];
            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    mismatchId + " " + Base64.getEncoder().encodeToString("abc".getBytes(StandardCharsets.UTF_8)));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, mismatchId);
            assertEquals(mismatchId + " ERROR", session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE));
            assertFalse(Files.exists(attachmentRoot.resolve("mismatch.txt")));
            awaitNoTempFiles(attachmentRoot);

            session.send(RemoteOpcodes.ATTACH_DOWNLOAD,
                    "req-7 " + RemoteProtocol.encodeBase64Url("../outside.txt"));
            final String downloadError = session.readPayload(RemoteOpcodes.ATTACH_DOWNLOAD_ERROR);
            assertTrue(downloadError.startsWith("req-7 "));

            session.send(RemoteOpcodes.ATTACH_DELETE,
                    "req-8 " + RemoteProtocol.encodeBase64Url("../outside.txt"));
            assertEquals("req-8 ERROR", session.readPayload(RemoteOpcodes.ATTACH_DELETE_DONE));

            Files.createDirectory(attachmentRoot.resolve("folder"));
            session.send(RemoteOpcodes.ATTACH_DELETE,
                    "req-9 " + RemoteProtocol.encodeBase64Url("folder"));
            assertEquals("req-9 ERROR", session.readPayload(RemoteOpcodes.ATTACH_DELETE_DONE));
            assertTrue(Files.isDirectory(attachmentRoot.resolve("folder")));

            final Path outside = tempDir.resolve("outside.txt");
            Files.writeString(outside, "outside");
            boolean symlinkSupported = true;
            try {
                Files.createSymbolicLink(attachmentRoot.resolve("link.txt"), outside);
            } catch (final UnsupportedOperationException | IOException | SecurityException e) {
                symlinkSupported = false;
            }
            if (symlinkSupported) {
                session.send(RemoteOpcodes.ATTACH_DELETE,
                        "req-10 " + RemoteProtocol.encodeBase64Url("link.txt"));
                assertEquals("req-10 ERROR", session.readPayload(RemoteOpcodes.ATTACH_DELETE_DONE));
                assertTrue(Files.isSymbolicLink(attachmentRoot.resolve("link.txt")));

                session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                        "req-11 " + RemoteProtocol.encodeBase64Url("link.txt") + " 1");
                final String[] linkUpload = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_ERROR).split(" ");
                assertEquals("req-11", linkUpload[0]);
                assertEquals("INVALID", linkUpload[1]);
                assertEquals("outside", Files.readString(outside));
            }
        }
    }

    @Test
    void concurrentTransfersAreBoundedAndDisconnectCleansTempFiles() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(100)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-concurrent");

        try (RawAttachmentSession first = new RawAttachmentSession(support.attachmentOnlyClient);
             RawAttachmentSession second = new RawAttachmentSession(support.fullClient)) {
            first.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("hold.txt") + " 4");
            final String transferId = first.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];

            second.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-2 " + RemoteProtocol.encodeBase64Url("second.txt") + " 4");
            assertEquals("req-2 BUSY", second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_ERROR));

            first.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    transferId + " " + Base64.getEncoder().encodeToString("abcd".getBytes(StandardCharsets.UTF_8)));
            first.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            assertEquals(transferId + " OK", first.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE));
            assertEquals("abcd", Files.readString(attachmentRoot.resolve("hold.txt")));

            second.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-3 " + RemoteProtocol.encodeBase64Url("second.txt") + " 4");
            second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY);
            assertTrue(hasTempFiles(attachmentRoot));
            second.close();
        }
        awaitNoTempFiles(attachmentRoot);
        assertFalse(Files.exists(attachmentRoot.resolve("second.txt")));
    }

    @Test
    void disconnectBeforeUploadReadyReleasesPermitAndTempFile() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(100)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-early-disconnect");

        final RawAttachmentSession early = new RawAttachmentSession(support.attachmentOnlyClient);
        early.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                "req-1 " + RemoteProtocol.encodeBase64Url("early.txt") + " 4");
        early.close();
        awaitNoTempFiles(attachmentRoot);

        try (RawAttachmentSession next = new RawAttachmentSession(support.attachmentOnlyClient)) {
            next.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-2 " + RemoteProtocol.encodeBase64Url("next.txt") + " 4");
            final String transferId = next.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            next.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    transferId + " " + Base64.getEncoder().encodeToString("next".getBytes(StandardCharsets.UTF_8)));
            next.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            assertEquals(transferId + " OK", next.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE));
            assertEquals("next", Files.readString(attachmentRoot.resolve("next.txt")));
            assertFalse(Files.exists(attachmentRoot.resolve("early.txt")));
        }
    }

    @Test
    void uploadTimeoutCleansTempFileAndReleasesPermit() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(100)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(250)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-timeout");

        try (RawAttachmentSession session = new RawAttachmentSession(support.attachmentOnlyClient)) {
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("slow.txt") + " 4");
            final String transferId = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            assertEquals(transferId + " ERROR", session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE));
            assertFalse(Files.exists(attachmentRoot.resolve("slow.txt")));
            awaitNoTempFiles(attachmentRoot);

            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-2 " + RemoteProtocol.encodeBase64Url("after.txt") + " 4");
            final String nextId = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    nextId + " " + Base64.getEncoder().encodeToString("next".getBytes(StandardCharsets.UTF_8)));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, nextId);
            assertEquals(nextId + " OK", session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE));
            assertEquals("next", Files.readString(attachmentRoot.resolve("after.txt")));
        }
    }

    @Test
    void attachmentChannelRequiresAttachmentCapability() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(100)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-capability");

        final DistributedAttachmentManager denied = new DistributedAttachmentManager("localhost", port,
                clientSecurity(support.dataOnlyClient, limits));
        try {
            assertFalse(denied.connectToServer());
        } finally {
            denied.disconnectFromServer();
        }

        final DistributedAttachmentManager allowed = new DistributedAttachmentManager("localhost", port,
                clientSecurity(support.attachmentOnlyClient, limits));
        try {
            assertTrue(allowed.connectToServer());
        } finally {
            allowed.disconnectFromServer();
        }
    }

    @Test
    void attachmentFrameBacklogIsBoundedAndPausesSessionReads() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-queue-backpressure");

        try (RawAttachmentSession realSession = new RawAttachmentSession(support.fullClient)) {
            final Set<?> delegates = delegates();
            await().atMost(5, TimeUnit.SECONDS).until(() -> delegates.size() == 1);
            final Object delegate = delegates.iterator().next();
            final Field executorField = delegate.getClass().getDeclaredField("executor");
            executorField.setAccessible(true);
            await().atMost(5, TimeUnit.SECONDS).until(() -> {
                try {
                    return executorField.get(delegate) != null;
                } catch (final IllegalAccessException e) {
                    return false;
                }
            });

            final Method onFrame =
                    delegate.getClass().getDeclaredMethod("onFrame", RemoteSession.class, RemoteFrame.class);
            onFrame.setAccessible(true);
            final QueuedFrameFakeSession fake = new QueuedFrameFakeSession();
            final String payload = "req " + RemoteProtocol.encodeBase64Url("missing.txt");
            long sequence = 0;
            onFrame.invoke(delegate, fake, new RemoteFrame('C', RemoteChannel.ATTACHMENT, fake.getSessionId(),
                    ++sequence, RemoteOpcodes.ATTACH_DELETE, RemoteProtocol.payloadUtf8(payload)));
            assertTrue(fake.sendEntered.await(5, TimeUnit.SECONDS), "worker must be blocked in the first request");

            for (int i = 0; i < 64; i++) {
                onFrame.invoke(delegate, fake, new RemoteFrame('C', RemoteChannel.ATTACHMENT,
                        fake.getSessionId(), ++sequence, RemoteOpcodes.ATTACH_DELETE,
                        RemoteProtocol.payloadUtf8(payload)));
            }
            assertTrue(fake.pauseCalls.get() > 0, "attachment backlog must pause session reads");
            assertNull(fake.protocolFailure.get(), "bounded backlog must be accepted");

            onFrame.invoke(delegate, fake, new RemoteFrame('C', RemoteChannel.ATTACHMENT, fake.getSessionId(),
                    ++sequence, RemoteOpcodes.ATTACH_DELETE, RemoteProtocol.payloadUtf8(payload)));
            assertEquals("Too many pending attachment requests", fake.protocolFailure.get(),
                    "frame beyond the bounded queue must fail the protocol");

            fake.releaseSend.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> fake.resumeCalls.get() > 0);
        }
    }

    @Test
    void delegateTrackingIsCleanedForPreHelloAndNormalSessions() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-delegate-tracking");
        final Set<?> delegates = delegates();
        assertTrue(delegates.isEmpty(), "no delegate should be tracked before a session is established");

        try (RemoteSecurityTestSupport.RawTlsClient early = new RemoteSecurityTestSupport.RawTlsClient(
                "localhost", port, support.sslContext(support.fullClient, support.clientTrustStore, "TLSv1.3"))) {
            assertTrue(delegates.isEmpty(), "pre-HELLO connection must not leave a delegate behind");
        }
        assertTrue(delegates.isEmpty(), "closing before HELLO must leave delegate tracking empty");

        try (RawAttachmentSession session = new RawAttachmentSession(support.fullClient)) {
            await().atMost(5, TimeUnit.SECONDS).until(() -> delegates.size() == 1);
        }
        await().atMost(5, TimeUnit.SECONDS).until(delegates::isEmpty);
    }

    @Test
    void stalledUploadWriteDoesNotDelayOtherTransferDeadline() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(2)
                .attachmentTransferTimeoutMillis(1200)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-stalled-deadline");

        final CountDownLatch handleLocked = new CountDownLatch(1);
        final CountDownLatch releaseHandle = new CountDownLatch(1);
        final AtomicReference<Object> handleRef = new AtomicReference<>();
        final AtomicReference<Throwable> holderFailure = new AtomicReference<>();
        final Thread holder = new Thread(() -> {
            try {
                final Object handle = handleRef.get();
                synchronized (handle) {
                    handleLocked.countDown();
                    releaseHandle.await(15, TimeUnit.SECONDS);
                }
            } catch (final Throwable t) {
                holderFailure.set(t);
            }
        }, "StalledAttachmentWrite");
        holder.setDaemon(true);
        try (RawAttachmentSession first = new RawAttachmentSession(support.fullClient);
             RawAttachmentSession second = new RawAttachmentSession(support.fullClient)) {
            first.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("stalled.txt") + " 4");
            final String firstTransferId = first.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            handleRef.set(activeUploadHandle(firstTransferId));
            holder.start();
            assertTrue(handleLocked.await(5, TimeUnit.SECONDS), "test must hold the stalled write monitor");

            first.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    firstTransferId + " " + Base64.getEncoder().encodeToString("abcd".getBytes(StandardCharsets.UTF_8)));
            awaitUploadBlockedIn("write");

            second.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-2 " + RemoteProtocol.encodeBase64Url("other.txt") + " 4");
            final String secondTransferId = second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            assertEquals(secondTransferId + " ERROR",
                    second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE),
                    "other transfer must expire while the first upload write is stalled");
            await().atMost(5, TimeUnit.SECONDS).until(() -> availableTransferPermits() == 2);
            assertTrue(releaseHandle.getCount() > 0, "stalled write must still be held while other deadline fires");
            awaitUploadBlockedIn("write");
        } finally {
            releaseHandle.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertNull(holderFailure.get(), String.valueOf(holderFailure.get()));
    }

    @Test
    void timedOutUploadCannotPublishAfterStalledFinalization() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(2000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-stalled-finalization");
        Files.writeString(attachmentRoot.resolve("seed.txt"), "seed");

        final CountDownLatch handleLocked = new CountDownLatch(1);
        final CountDownLatch releaseHandle = new CountDownLatch(1);
        final AtomicReference<Object> handleRef = new AtomicReference<>();
        final AtomicReference<Throwable> holderFailure = new AtomicReference<>();
        final Thread holder = new Thread(() -> {
            try {
                final Object handle = handleRef.get();
                synchronized (handle) {
                    handleLocked.countDown();
                    releaseHandle.await(15, TimeUnit.SECONDS);
                }
            } catch (final Throwable t) {
                holderFailure.set(t);
            }
        }, "StalledAttachmentFinalization");
        holder.setDaemon(true);
        try (RawAttachmentSession session = new RawAttachmentSession(support.fullClient)) {
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("finalized.txt") + " 4");
            final String transferId = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            handleRef.set(activeUploadHandle(transferId));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    transferId + " " + Base64.getEncoder().encodeToString("data".getBytes(StandardCharsets.UTF_8)));
            session.send(RemoteOpcodes.ATTACH_DELETE,
                    "req-seed " + RemoteProtocol.encodeBase64Url("seed.txt"));
            assertEquals("req-seed OK", session.readPayload(RemoteOpcodes.ATTACH_DELETE_DONE));

            holder.start();
            assertTrue(handleLocked.await(5, TimeUnit.SECONDS), "test must hold the finalization monitor");
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);
            awaitUploadBlockedIn("finish");
            assertEquals(transferId + " ERROR", session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE),
                    "upload must time out during stalled finalization");
            assertFalse(Files.exists(attachmentRoot.resolve("finalized.txt")),
                    "timed-out upload must not publish its target");
            await().atMost(5, TimeUnit.SECONDS).until(() -> availableTransferPermits() == 1);
            assertTrue(releaseHandle.getCount() > 0, "finalization must still be held when timeout fires");
        } finally {
            releaseHandle.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(5));
        }
        assertNull(holderFailure.get(), String.valueOf(holderFailure.get()));
        assertFalse(Files.exists(attachmentRoot.resolve("finalized.txt")),
                "timed-out upload must remain unpublished after finalization unblocks");
        awaitNoTempFiles(attachmentRoot);
    }

    @Test
    void stalledFinalizationAndClosePreserveTimeoutAndOtherSessionProgress() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(1200)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-stalling-finalization"), limits);
        store.stallForceOnce.set(true);
        store.stallCloseOnce.set(true);
        startAttachmentServer(limits, "wire-stalling-finalization", store);

        try (RawAttachmentSession first = new RawAttachmentSession(support.fullClient);
             RawAttachmentSession second = new RawAttachmentSession(support.fullClient)) {
            first.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("finalized.txt") + " 4");
            final String transferId = first.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            first.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    transferId + " " + Base64.getEncoder().encodeToString("data".getBytes(StandardCharsets.UTF_8)));
            first.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);

            assertTrue(store.forceEntered.await(5, TimeUnit.SECONDS),
                    "finalization must enter the stalled storage force operation");
            assertEquals(transferId + " ERROR", first.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE),
                    "timeout must complete without waiting for stalled finalization or close");
            assertTrue(store.closeEntered.await(5, TimeUnit.SECONDS),
                    "physical cleanup must enter the stalled close operation");
            await().atMost(5, TimeUnit.SECONDS).until(() -> server.pendingCleanups() == 1);
            assertEquals(1, availableTransferPermits(), "timeout must release admission before storage cleanup finishes");

            final ThreadPoolExecutor cleanup = cleanupExecutor();
            assertEquals(2, cleanup.getMaximumPoolSize(), "cleanup threads must stay bounded");
            assertTrue(cleanup.getQueue() instanceof ArrayBlockingQueue);
            assertTrue(((ArrayBlockingQueue<?>) cleanup.getQueue()).remainingCapacity() <= 64,
                    "cleanup queue must stay bounded independently of transfer admission");

            second.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-2 " + RemoteProtocol.encodeBase64Url("other.txt") + " 4");
            final String secondId = second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            second.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    secondId + " " + Base64.getEncoder().encodeToString("abcd".getBytes(StandardCharsets.UTF_8)));
            second.send(RemoteOpcodes.ATTACH_UPLOAD_END, secondId);
            assertEquals(secondId + " OK", second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE),
                    "unrelated session must progress while storage cleanup is stalled");
            assertEquals("abcd", Files.readString(attachmentRoot.resolve("other.txt")));
            assertTrue(store.releaseForce.getCount() > 0 && store.releaseClose.getCount() > 0,
                    "both storage stalls must still be active during assertions");
            assertFalse(Files.exists(attachmentRoot.resolve("finalized.txt")),
                    "timed-out upload must not publish its target");

            store.releaseForce.countDown();
            store.releaseClose.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> server.pendingCleanups() == 0);
            awaitNoTempFiles(attachmentRoot);
        } finally {
            store.releaseForce.countDown();
            store.releaseClose.countDown();
        }
        assertFalse(Files.exists(attachmentRoot.resolve("finalized.txt")),
                "timed-out upload must remain unpublished after storage unblocks");
        awaitNoTempFiles(attachmentRoot);
    }

    @Test
    void disconnectCleanupRunsOffEventLoopWithBoundedAccounting() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-stalling-disconnect"), limits);
        store.stallCloseOnce.set(true);
        startAttachmentServer(limits, "wire-stalling-disconnect", store);

        final RawAttachmentSession first = new RawAttachmentSession(support.fullClient);
        try {
            first.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("stalled.txt") + " 4");
            first.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY);
            await().atMost(5, TimeUnit.SECONDS).until(() -> delegates().size() == 1);
            first.close();

            assertTrue(store.closeEntered.await(5, TimeUnit.SECONDS),
                    "disconnect cleanup must start physical close off the event loop");
            await().atMost(5, TimeUnit.SECONDS).until(() -> server.pendingCleanups() == 1);
            await().atMost(5, TimeUnit.SECONDS).until(() -> delegates().isEmpty());

            try (RawAttachmentSession second = new RawAttachmentSession(support.fullClient)) {
                second.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                        "req-2 " + RemoteProtocol.encodeBase64Url("after-disconnect.txt") + " 4");
                final String secondId = second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
                second.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                        secondId + " " + Base64.getEncoder()
                                .encodeToString("next".getBytes(StandardCharsets.UTF_8)));
                second.send(RemoteOpcodes.ATTACH_UPLOAD_END, secondId);
                assertEquals(secondId + " OK", second.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE),
                        "other connections must progress while disconnect cleanup is stalled");
                assertEquals("next", Files.readString(attachmentRoot.resolve("after-disconnect.txt")));
                assertTrue(store.releaseClose.getCount() > 0,
                        "cleanup close must still be stalled during progress assertions");
            }
        } finally {
            first.close();
            store.releaseClose.countDown();
        }
        await().atMost(5, TimeUnit.SECONDS).until(() -> server.pendingCleanups() == 0);
        awaitNoTempFiles(attachmentRoot);
        assertFalse(Files.exists(attachmentRoot.resolve("stalled.txt")));
    }

    @Test
    void commitBoundaryReleasesPermitBeforeStalledAtomicMove() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(1500)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final StallingAttachmentStore store =
                new StallingAttachmentStore(tempDir.resolve("wire-stalling-move"), limits);
        store.stallMoveOnce.set(true);
        startAttachmentServer(limits, "wire-stalling-move", store);

        try (RawAttachmentSession session = new RawAttachmentSession(support.fullClient)) {
            session.send(RemoteOpcodes.ATTACH_UPLOAD_BEGIN,
                    "req-1 " + RemoteProtocol.encodeBase64Url("moved.txt") + " 4");
            final String transferId = session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_READY).split(" ")[1];
            session.send(RemoteOpcodes.ATTACH_UPLOAD_CHUNK,
                    transferId + " " + Base64.getEncoder().encodeToString("move".getBytes(StandardCharsets.UTF_8)));
            session.send(RemoteOpcodes.ATTACH_UPLOAD_END, transferId);

            assertTrue(store.moveEntered.await(5, TimeUnit.SECONDS),
                    "finalization must reach the filesystem commit boundary");
            await().atMost(5, TimeUnit.SECONDS).until(() -> availableTransferPermits() == 1);
            Thread.sleep(1750L);
            assertTrue(store.releaseMove.getCount() > 0,
                    "commit boundary deadline must release the permit while the move is stalled");
            assertFalse(Files.exists(attachmentRoot.resolve("moved.txt")),
                    "stalled move must not publish before it completes");
            store.releaseMove.countDown();
            assertEquals(transferId + " OK", session.readPayload(RemoteOpcodes.ATTACH_UPLOAD_DONE));
            assertEquals("move", Files.readString(attachmentRoot.resolve("moved.txt")));
        } finally {
            store.releaseMove.countDown();
        }
        await().atMost(5, TimeUnit.SECONDS).until(() -> server.pendingCleanups() == 0);
        awaitNoTempFiles(attachmentRoot);
    }

    @Test
    void slowReceiverBoundsQueuedDownloadBytesAndRetainsPermitUntilDrain() throws Exception {
        final int fileSize = 16 * 1024 * 1024;
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(24L * 1024 * 1024)
                .maxConcurrentAttachmentTransfers(1)
                .attachmentTransferTimeoutMillis(60000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-slow-download");

        final byte[] data = new byte[fileSize];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        Files.write(attachmentRoot.resolve("slow.bin"), data);

        try (RawAttachmentSession slow = new RawAttachmentSession(support.fullClient, 4096)) {
            slow.send(RemoteOpcodes.ATTACH_DOWNLOAD, "req-slow "
                    + RemoteProtocol.encodeBase64Url("slow.bin"));
            await().atMost(15, TimeUnit.SECONDS).until(() -> {
                final RemoteSession session = activeSession();
                return session != null && session.pendingOutboundBytes() > 0
                        && activeDownloadCount() > 0 && downloadThreadBlockedInFlowControl();
            });
            Thread.sleep(200L);
            assertTrue(downloadThreadBlockedInFlowControl(),
                    "slow receiver must block download production at the write bound");
            final RemoteSession session = activeSession();
            final long maxPending = session.maxPendingOutboundBytes();
            assertEquals(Math.max(limits.maxFrameBytes() * 2L, 128L * 1024L), maxPending,
                    "outbound queue budget must be finite and derived from configured limits");
            assertTrue(session.pendingOutboundBytes() > 0
                            && session.pendingOutboundBytes() <= maxPending,
                    "queued download bytes must stay within the outbound bound");
            assertEquals(0, availableTransferPermits(),
                    "download permit must remain held while outbound bytes are queued");
            assertTrue(activeDownloadCount() > 0, "download must remain registered until its final write settles");

            try (RawAttachmentSession second = new RawAttachmentSession(support.fullClient)) {
                second.send(RemoteOpcodes.ATTACH_DOWNLOAD, "req-busy "
                        + RemoteProtocol.encodeBase64Url("slow.bin"));
                assertEquals("req-busy BUSY", second.readPayload(RemoteOpcodes.ATTACH_DOWNLOAD_ERROR),
                        "no second transfer may be admitted while the slow download holds its permit");
            }

            assertEquals("req-slow " + fileSize, slow.readPayload(RemoteOpcodes.ATTACH_DOWNLOAD_BEGIN));
            final ByteArrayOutputStream received = new ByteArrayOutputStream(fileSize);
            while (true) {
                final RemoteFrame frame = slow.readFrame();
                if (RemoteOpcodes.ATTACH_DOWNLOAD_CHUNK.equals(frame.opcode())) {
                    final String[] fields = RemoteProtocol.decodeUtf8(frame.payload(),
                            serverLimits.maxMessageBytes()).split(" ");
                    assertEquals(2, fields.length);
                    assertEquals("req-slow", fields[0]);
                    received.write(Base64.getDecoder().decode(fields[1]));
                } else if (RemoteOpcodes.ATTACH_DOWNLOAD_END.equals(frame.opcode())) {
                    assertEquals("req-slow", RemoteProtocol.decodeUtf8(frame.payload(),
                            serverLimits.maxMessageBytes()));
                    break;
                } else {
                    throw new AssertionError("Unexpected download frame: " + frame.opcode());
                }
            }
            assertArrayEquals(data, received.toByteArray(), "drained download must match the requested file");
            await().atMost(5, TimeUnit.SECONDS).until(() -> availableTransferPermits() == 1);
            await().atMost(5, TimeUnit.SECONDS).until(() -> activeDownloadCount() == 0);
            await().atMost(5, TimeUnit.SECONDS).until(() -> {
                final RemoteSession remaining = activeSession();
                return remaining == null || remaining.pendingOutboundBytes() == 0;
            });
        }
    }

    private ThreadPoolExecutor cleanupExecutor() throws Exception {
        final Field cleanupField = AttachmentTransferServer.class.getDeclaredField("cleanupExecutor");
        cleanupField.setAccessible(true);
        return (ThreadPoolExecutor) cleanupField.get(server);
    }

    private RemoteSession activeSession() throws Exception {
        for (final Object delegate : delegates()) {
            final Field sessionField = delegate.getClass().getDeclaredField("session");
            sessionField.setAccessible(true);
            final Object session = sessionField.get(delegate);
            if (session instanceof RemoteSession remote && remote.isOpen()) {
                return remote;
            }
        }
        return null;
    }

    private int activeDownloadCount() throws Exception {
        int count = 0;
        for (final Object delegate : delegates()) {
            final Field downloadsField = delegate.getClass().getDeclaredField("downloads");
            downloadsField.setAccessible(true);
            count += ((Map<?, ?>) downloadsField.get(delegate)).size();
        }
        return count;
    }

    private static boolean downloadThreadBlockedInFlowControl() {
        return Thread.getAllStackTraces().entrySet().stream()
                .anyMatch(entry -> entry.getKey().getName().contains("Attachment Session")
                        && Arrays.stream(entry.getValue()).anyMatch(frame ->
                        frame.getClassName().equals("jgnash.engine.remote.NettyRemoteSession")
                                && frame.getMethodName().equals("sendFlowControlled")));
    }

    private static final class StallingAttachmentStore extends AttachmentStore {
        private final AtomicBoolean stallForceOnce = new AtomicBoolean(false);
        private final AtomicBoolean stallCloseOnce = new AtomicBoolean(false);
        private final AtomicBoolean stallMoveOnce = new AtomicBoolean(false);
        private final AtomicBoolean stallEveryClose = new AtomicBoolean(false);
        private final AtomicBoolean ignoreMoveInterrupts = new AtomicBoolean(false);
        private final AtomicBoolean stallAllMoves = new AtomicBoolean(false);
        private final AtomicBoolean stallDeleteOnce = new AtomicBoolean(false);
        private final AtomicBoolean ignoreDeleteInterrupts = new AtomicBoolean(false);
        private final AtomicInteger createdUploads = new AtomicInteger();
        private final List<StallingUploadHandle> uploads = new CopyOnWriteArrayList<>();
        private final CountDownLatch forceEntered = new CountDownLatch(1);
        private final CountDownLatch releaseForce = new CountDownLatch(1);
        private final CountDownLatch closeEntered = new CountDownLatch(1);
        private final CountDownLatch releaseClose = new CountDownLatch(1);
        private final CountDownLatch moveEntered = new CountDownLatch(1);
        private final CountDownLatch releaseMove = new CountDownLatch(1);
        private final CountDownLatch cleanupCloseEntered = new CountDownLatch(1);
        private final CountDownLatch releaseCleanupClose = new CountDownLatch(1);
        private final CountDownLatch multiMoveEntered = new CountDownLatch(3);
        private final CountDownLatch deleteEntered = new CountDownLatch(1);
        private final CountDownLatch releaseDelete = new CountDownLatch(1);

        private StallingAttachmentStore(final Path root, final RemoteLimits limits) {
            this(root, limits, false);
        }

        private StallingAttachmentStore(final Path root, final RemoteLimits limits, final boolean stallAllCloses) {
            super(root, limits);
            stallEveryClose.set(stallAllCloses);
        }

        @Override
        public boolean delete(final String name) throws IOException {
            if (stallDeleteOnce.compareAndSet(true, false)) {
                deleteEntered.countDown();
                while (true) {
                    try {
                        if (!releaseDelete.await(15, TimeUnit.SECONDS)) {
                            throw new IOException("Timed out waiting to release stalled delete");
                        }
                        break;
                    } catch (final InterruptedException e) {
                        if (!ignoreDeleteInterrupts.get()) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted while stalled in delete", e);
                        }
                    }
                }
            }
            return super.delete(name);
        }

        @Override
        protected UploadHandle createUploadHandle(final String name, final Path tempPath, final FileChannel channel,
                                                  final long declaredSize) {
            createdUploads.incrementAndGet();
            final StallingUploadHandle handle =
                    new StallingUploadHandle(this, name, tempPath, channel, declaredSize);
            uploads.add(handle);
            return handle;
        }

        private List<StallingUploadHandle> uploads() {
            return uploads;
        }
    }

    private static final class StallingUploadHandle extends AttachmentStore.UploadHandle {
        private final StallingAttachmentStore stallingStore;
        private volatile boolean channelClosed;

        private StallingUploadHandle(final StallingAttachmentStore store, final String name, final Path tempPath,
                                     final FileChannel channel, final long declaredSize) {
            super(store, name, tempPath, channel, declaredSize);
            this.stallingStore = store;
        }

        private boolean isChannelClosed() {
            return channelClosed;
        }

        @Override
        protected void forceChannel() throws IOException {
            if (stallingStore.stallForceOnce.compareAndSet(true, false)) {
                stallingStore.forceEntered.countDown();
                awaitLatch(stallingStore.releaseForce);
            }
            super.forceChannel();
        }

        @Override
        protected void closeChannel() throws IOException {
            if (stallingStore.stallEveryClose.get()) {
                stallingStore.cleanupCloseEntered.countDown();
                awaitLatch(stallingStore.releaseCleanupClose);
            }
            if (stallingStore.stallCloseOnce.compareAndSet(true, false)) {
                stallingStore.closeEntered.countDown();
                awaitLatch(stallingStore.releaseClose);
            }
            super.closeChannel();
            channelClosed = true;
        }

        @Override
        protected void moveTempToTarget(final Path target) throws IOException {
            if (stallingStore.stallAllMoves.get()) {
                stallingStore.multiMoveEntered.countDown();
                awaitLatch(stallingStore.releaseMove, true);
            } else if (stallingStore.stallMoveOnce.compareAndSet(true, false)) {
                stallingStore.moveEntered.countDown();
                awaitLatch(stallingStore.releaseMove, stallingStore.ignoreMoveInterrupts.get());
            }
            super.moveTempToTarget(target);
        }

        private static void awaitLatch(final CountDownLatch latch) throws IOException {
            awaitLatch(latch, false);
        }

        private static void awaitLatch(final CountDownLatch latch, final boolean ignoreInterrupts) throws IOException {
            while (true) {
                try {
                    if (!latch.await(15, TimeUnit.SECONDS)) {
                        throw new IOException("Timed out waiting to release stalled storage operation");
                    }
                    return;
                } catch (final InterruptedException e) {
                    if (!ignoreInterrupts) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while stalled in storage operation", e);
                    }
                }
            }
        }
    }

    private static void awaitUploadBlockedIn(final String methodName) throws Exception {
        await().atMost(5, TimeUnit.SECONDS).until(() -> Thread.getAllStackTraces().entrySet().stream()
                .anyMatch(entry -> entry.getKey().getName().contains("Attachment Session")
                        && Arrays.stream(entry.getValue()).anyMatch(frame ->
                        frame.getClassName().equals("jgnash.engine.attachment.AttachmentStore$UploadHandle")
                                && frame.getMethodName().equals(methodName))));
    }

    private Set<?> delegates() throws Exception {
        final Field delegatesField = AttachmentTransferServer.class.getDeclaredField("delegates");
        delegatesField.setAccessible(true);
        return (Set<?>) delegatesField.get(server);
    }

    private Object activeUploadHandle(final String transferId) throws Exception {
        for (final Object delegate : delegates()) {
            final Field uploadsField = delegate.getClass().getDeclaredField("uploads");
            uploadsField.setAccessible(true);
            final Map<?, ?> uploads = (Map<?, ?>) uploadsField.get(delegate);
            final Object active = uploads.get(transferId);
            if (active != null) {
                final Field handleField = active.getClass().getDeclaredField("handle");
                handleField.setAccessible(true);
                return handleField.get(active);
            }
        }
        throw new AssertionError("active upload not found for " + transferId);
    }

    private int availableTransferPermits() {
        try {
            final Field permitsField = AttachmentTransferServer.class.getDeclaredField("transferPermits");
            permitsField.setAccessible(true);
            return ((Semaphore) permitsField.get(server)).availablePermits();
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private int availableCleanupSlots() {
        try {
            final Field slotsField = AttachmentTransferServer.class.getDeclaredField("cleanupSlots");
            slotsField.setAccessible(true);
            return ((Semaphore) slotsField.get(server)).availablePermits();
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static final class QueuedFrameFakeSession implements RemoteSession {

        private final CountDownLatch sendEntered = new CountDownLatch(1);
        private final CountDownLatch releaseSend = new CountDownLatch(1);
        private final AtomicBoolean blockFirstSend = new AtomicBoolean(true);
        private final AtomicInteger pauseCalls = new AtomicInteger();
        private final AtomicInteger resumeCalls = new AtomicInteger();
        private final AtomicReference<String> protocolFailure = new AtomicReference<>();

        @Override
        public String getSessionId() {
            return "queued-frame-session";
        }

        @Override
        public String getPrincipal() {
            return "QUEUED_FRAME";
        }

        @Override
        public Set<RemoteCapability> getCapabilities() {
            return Set.of(RemoteCapability.ATTACHMENT);
        }

        @Override
        public X509Certificate getPeerCertificate() {
            return null;
        }

        @Override
        public RemoteChannel getChannel() {
            return RemoteChannel.ATTACHMENT;
        }

        @Override
        public String getRemoteAddress() {
            return "127.0.0.1";
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void send(final String opcode, final byte[] payload) throws RemoteSecurityException {
            if (blockFirstSend.compareAndSet(true, false)) {
                sendEntered.countDown();
                try {
                    if (!releaseSend.await(5, TimeUnit.SECONDS)) {
                        throw new RemoteSecurityException("Timed out waiting to release blocked send");
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RemoteSecurityException("Interrupted while blocked in send", e);
                }
            }
        }

        @Override
        public void requireCapability(final RemoteCapability capability) {
            // fake session is pre-authorized
        }

        @Override
        public void failProtocol(final String reason) {
            protocolFailure.compareAndSet(null, reason);
        }

        @Override
        public void close() {
            // no-op
        }

        @Override
        public void setReadsPaused(final boolean paused) {
            if (paused) {
                pauseCalls.incrementAndGet();
            } else {
                resumeCalls.incrementAndGet();
            }
        }
    }

    @Test
    void publicLookupCancellationDelegatesToDownloadLifecycleAndRejectsAfterCommit() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final Path resultFile = tempDir.resolve("lookup-committed-result.bin");
        Files.writeString(resultFile, "committed");

        final Path openTempDir = Files.createTempDirectory(tempDir, "lookup-open-");
        final ControlledAttachmentClient openClient = new ControlledAttachmentClient(openTempDir);
        final Object openState = newControlledDownloadState(openClient, "req-open", "open.bin");
        @SuppressWarnings("unchecked")
        final CompletableFuture<Path> openDownload =
                (CompletableFuture<Path>) getField(openState, "future");
        openClient.setNextDownload(openDownload);
        final DistributedAttachmentManager openManager = new DistributedAttachmentManager("localhost", 1,
                clientSecurity(support.fullClient, limits));
        setField(openManager, "fileClient", openClient);
        try {
            final Future<Path> lookup = openManager.getAttachment("open.bin");
            assertTrue(openClient.downloadCalled.await(5, TimeUnit.SECONDS));
            await().atMost(5, TimeUnit.SECONDS).until(() -> lookupHasDownload(lookup));
            assertTrue(lookup.cancel(true),
                    "public cancellation must win while the download lifecycle is OPEN");
            assertTrue(lookup.isCancelled());
            assertTrue(openDownload.isCancelled(),
                    "public cancellation must cancel the underlying download lifecycle");
        } finally {
            openManager.disconnectFromServer();
        }

        final Path committedTempDir = Files.createTempDirectory(tempDir, "lookup-committed-");
        final ControlledAttachmentClient committedClient =
                new ControlledAttachmentClient(committedTempDir);
        final Object committedState = newControlledDownloadState(committedClient, "req-committed",
                "committed.bin");
        @SuppressWarnings("unchecked")
        final CompletableFuture<Path> committedDownload =
                (CompletableFuture<Path>) getField(committedState, "future");
        ((AtomicInteger) getField(committedState, "lifecycle")).set(1);
        committedClient.setNextDownload(committedDownload);
        final DistributedAttachmentManager committedManager =
                new DistributedAttachmentManager("localhost", 1,
                        clientSecurity(support.fullClient, limits));
        setField(committedManager, "fileClient", committedClient);
        try {
            final Future<Path> lookup = committedManager.getAttachment("committed.bin");
            assertTrue(committedClient.downloadCalled.await(5, TimeUnit.SECONDS));
            await().atMost(5, TimeUnit.SECONDS).until(() -> lookupHasDownload(lookup));
            assertFalse(lookup.cancel(true),
                    "public cancellation must be rejected once the download commit won");
            assertFalse(lookup.isCancelled());
            committedDownload.complete(resultFile);
            assertEquals(resultFile, lookup.get(5, TimeUnit.SECONDS),
                    "caller must receive the committed move outcome after cancellation is rejected");
        } finally {
            committedManager.disconnectFromServer();
        }
    }

    @Test
    void lookupRacingSchedulerShutdownSettlesPublicFutureAndRemovesPartialDownloadState() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-scheduler-shutdown");
        final Path serverOnly = attachmentRoot.resolve("scheduled.txt");
        Files.writeString(serverOnly, "scheduled-content");
        final DistributedAttachmentManager manager = new DistributedAttachmentManager("localhost", port,
                clientSecurity(support.fullClient, limits));
        try {
            assertTrue(manager.connectToServer());
            final AttachmentTransferClient client = (AttachmentTransferClient) getField(manager, "fileClient");
            final ScheduledExecutorService scheduler =
                    (ScheduledExecutorService) getField(client, "scheduler");
            scheduler.shutdownNow();

            final Future<Path> lookup = manager.getAttachment("scheduled.txt");
            assertNull(lookup.get(5, TimeUnit.SECONDS),
                    "deadline scheduler shutdown during registration must settle the public lookup");
            @SuppressWarnings("unchecked")
            final Map<String, ?> downloads = (Map<String, ?>) getField(client, "downloads");
            assertTrue(downloads.isEmpty(),
                    "scheduler rejection must remove the partially registered download state");
        } finally {
            manager.disconnectFromServer();
        }
    }

    @Test
    void publicLookupStartupFailureCompletesFutureExceptionally() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final Path cacheDir = Files.createTempDirectory(tempDir, "lookup-startup-failure-");
        final AttachmentTransferClient failingClient = new AttachmentTransferClient(cacheDir) {
            @Override
            CompletableFuture<Path> download(final String name) {
                throw new RejectedExecutionException("deadline scheduler stopped");
            }
        };
        final DistributedAttachmentManager manager = new DistributedAttachmentManager("localhost", 1,
                clientSecurity(support.fullClient, limits));
        setField(manager, "fileClient", failingClient);
        try {
            final Future<Path> lookup = manager.getAttachment("fail.bin");
            final ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> lookup.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof IOException,
                    "lookup startup failure must be reported to the caller: " + failure.getCause());
            assertTrue(lookup.isDone());
            assertFalse(lookup.isCancelled());
        } finally {
            manager.disconnectFromServer();
        }
    }

    @Test
    void disconnectWhileCommittedLookupUnresolvedDefersCacheCleanupAndReturnsTransferOutcome() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final Path clientDir = Files.createTempDirectory(tempDir, "lookup-disconnect-client-");
        final ControlledAttachmentClient client = new ControlledAttachmentClient(clientDir);
        final Object state = newControlledDownloadState(client, "req-disconnect", "disconnect.bin");
        @SuppressWarnings("unchecked")
        final CompletableFuture<Path> download =
                (CompletableFuture<Path>) getField(state, "future");
        ((AtomicInteger) getField(state, "lifecycle")).set(1);
        client.setNextDownload(download);
        final DistributedAttachmentManager manager = new DistributedAttachmentManager("localhost", 1,
                clientSecurity(support.fullClient, limits));
        setField(manager, "fileClient", client);
        final Path cacheDir = (Path) getField(manager, "tempAttachmentPath");
        final Path marker = cacheDir.resolve("keep.tmp");
        Files.writeString(marker, "cache-content");
        try {
            final Future<Path> lookup = manager.getAttachment("disconnect.bin");
            assertTrue(client.downloadCalled.await(5, TimeUnit.SECONDS));
            await().atMost(5, TimeUnit.SECONDS).until(() -> lookupHasDownload(lookup));

            manager.disconnectFromServer();
            Thread.sleep(150L);
            assertFalse(lookup.isDone(),
                    "committed lookup must remain pending until the cache move outcome settles");
            assertTrue(Files.exists(marker),
                    "cache cleanup must be deferred while a committed move is unresolved");

            final Path outcome = cacheDir.resolve("disconnect.bin");
            Files.writeString(outcome, "committed-outcome");
            download.complete(outcome);
            final Path delivered = lookup.get(5, TimeUnit.SECONDS);
            assertNotNull(delivered, "disconnect must report the committed transfer outcome");
            assertFalse(delivered.startsWith(cacheDir),
                    "delivered result must be handed off outside the disposable cache directory");
            assertEquals("committed-outcome", Files.readString(delivered),
                    "the delivered handoff result must remain readable after disconnect cleanup");
            await().atMost(5, TimeUnit.SECONDS).until(() -> !Files.exists(marker));
            await().atMost(5, TimeUnit.SECONDS).until(() -> !Files.exists(cacheDir));
            assertTrue(Files.exists(delivered),
                    "delivered result must survive deferred cache cleanup for caller handoff");
        } finally {
            manager.disconnectFromServer();
        }
    }

    @Test
    void disconnectCleanupDeletesReplacementContentAtDeliveredCachePath() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final DistributedAttachmentManager manager = new DistributedAttachmentManager("localhost", 1,
                clientSecurity(support.fullClient, limits));
        final Path cacheDir = (Path) getField(manager, "tempAttachmentPath");
        final Path cachedPath = cacheDir.resolve("replacement.bin");
        Files.writeString(cachedPath, "delivered-content");
        try {
            final Future<Path> lookup = manager.getAttachment("replacement.bin");
            final Path delivered = lookup.get(5, TimeUnit.SECONDS);
            assertNotNull(delivered, "cached attachment lookup must succeed");
            assertFalse(delivered.startsWith(cacheDir),
                    "cached attachment must be handed off outside the cache directory");
            assertEquals("delivered-content", Files.readString(delivered));
            final long changedTime = Files.getLastModifiedTime(delivered).toMillis() + 5000L;
            assertTrue(delivered.toFile().setLastModified(changedTime),
                    "test must be able to change the delivered handoff modification time");

            final Path replacement = cacheDir.resolve("replacement.bin");
            Files.writeString(replacement, "replacement-content-never-delivered");

            manager.disconnectFromServer();
            await().atMost(5, TimeUnit.SECONDS).until(() -> !Files.exists(replacement));
            assertFalse(Files.exists(cacheDir),
                    "cache directory with only undelivered replacement content must be removed");
            assertTrue(Files.exists(delivered),
                    "delivered handoff file must remain regardless of cache replacement or metadata");
            assertEquals("delivered-content", Files.readString(delivered));
        } finally {
            manager.disconnectFromServer();
        }
    }

    @Test
    void concurrentCacheHitsShareSourceAndReceiveIndependentHandoffs() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final BarrierHandoffManager manager = new BarrierHandoffManager("localhost", 1,
                clientSecurity(support.fullClient, limits));
        final Path cacheDir = (Path) getField(manager, "tempAttachmentPath");
        final Path deliveredRoot = (Path) getField(manager, "deliveredAttachmentPath");
        final Path cachedPath = cacheDir.resolve("shared.bin");
        Files.writeString(cachedPath, "shared-content");
        try {
            final Future<Path> first = manager.getAttachment("shared.bin");
            final Future<Path> second = manager.getAttachment("shared.bin");
            assertTrue(manager.copiesStarted.await(5, TimeUnit.SECONDS),
                    "both concurrent lookups must reach handoff creation");
            manager.allowCopy.countDown();
            final Path firstDelivered = first.get(5, TimeUnit.SECONDS);
            final Path secondDelivered = second.get(5, TimeUnit.SECONDS);
            assertNotNull(firstDelivered, "first concurrent cache hit must succeed");
            assertNotNull(secondDelivered, "second concurrent cache hit must succeed");
            assertNotEquals(firstDelivered, secondDelivered,
                    "concurrent cache hits must receive independently owned handoffs");
            assertFalse(firstDelivered.startsWith(cacheDir));
            assertFalse(secondDelivered.startsWith(cacheDir));
            assertTrue(firstDelivered.startsWith(deliveredRoot));
            assertTrue(secondDelivered.startsWith(deliveredRoot));
            assertEquals("shared-content", Files.readString(firstDelivered));
            assertEquals("shared-content", Files.readString(secondDelivered));
            assertTrue(Files.exists(cachedPath),
                    "handoff copies must leave the cache source available to concurrent readers");
            assertEquals("shared-content", Files.readString(cachedPath));
        } finally {
            manager.disconnectFromServer();
        }
    }

    @Test
    void stalledHandoffCopyDoesNotBlockCancelOrDisconnectAndDiscardsCanceledHandoff()
            throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final StalledHandoffManager manager = new StalledHandoffManager("localhost", 1,
                clientSecurity(support.fullClient, limits));
        final Path cacheDir = (Path) getField(manager, "tempAttachmentPath");
        final Path deliveredRoot = (Path) getField(manager, "deliveredAttachmentPath");
        final Path cachedPath = cacheDir.resolve("stalled.bin");
        Files.writeString(cachedPath, "stalled-content");
        try {
            final Future<Path> lookup = manager.getAttachment("stalled.bin");
            assertTrue(manager.copyStarted.await(5, TimeUnit.SECONDS));
            assertTimeout(Duration.ofSeconds(2),
                    () -> assertTrue(lookup.cancel(true),
                            "caller cancellation must win before cached handoff publication"));
            assertTimeout(Duration.ofSeconds(2), manager::disconnectFromServer,
                    "disconnect must not wait for a stalled handoff copy");
            manager.allowCopy.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> !Files.exists(cacheDir));
            await().atMost(5, TimeUnit.SECONDS).until(() -> directoryEmpty(deliveredRoot));
            assertTrue(lookup.isCancelled());
        } finally {
            manager.allowCopy.countDown();
            manager.disconnectFromServer();
        }
    }

    @Test
    void committedDownloadHandoffSurvivesDisconnectWithoutInterruption() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .attachmentTransferTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        startAttachmentServer(limits, "wire-handoff-disconnect");
        final Path serverFile = attachmentRoot.resolve("interruptible.bin");
        Files.writeString(serverFile, "interruptible-content");
        final InterruptibleHandoffManager manager = new InterruptibleHandoffManager("localhost", port,
                clientSecurity(support.fullClient, limits));
        final Path cacheDir = (Path) getField(manager, "tempAttachmentPath");
        try {
            assertTrue(manager.connectToServer());
            final Future<Path> lookup = manager.getAttachment("interruptible.bin");
            assertTrue(manager.copyStarted.await(5, TimeUnit.SECONDS),
                    "download completion must reach the handoff copy on the serial worker");
            assertTimeout(Duration.ofSeconds(2), manager::disconnectFromServer,
                    "disconnect must not wait for the committed handoff copy");
            Thread.sleep(200);
            assertFalse(manager.copyInterrupted,
                    "disconnect must allow a committed handoff copy to finish");
            assertFalse(lookup.isDone(),
                    "disconnect must not complete a committed lookup with a failed handoff");
            manager.allowCopy.countDown();
            final Path delivered = lookup.get(5, TimeUnit.SECONDS);
            assertNotNull(delivered, "committed handoff must remain available after disconnect");
            assertFalse(delivered.startsWith(cacheDir));
            assertEquals("interruptible-content", Files.readString(delivered));
            await().atMost(5, TimeUnit.SECONDS).until(() -> !Files.exists(cacheDir));
            assertTrue(Files.exists(delivered));
        } finally {
            manager.allowCopy.countDown();
            manager.disconnectFromServer();
        }
    }

    @Test
    void preCompletedDownloadHandoffSurvivesDisconnectOnLookupWorker() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final InterruptibleHandoffManager manager = new InterruptibleHandoffManager("localhost", 1,
                clientSecurity(support.fullClient, limits));
        final Path cacheDir = (Path) getField(manager, "tempAttachmentPath");
        final Path downloaded = cacheDir.resolve("downloaded.bin");
        Files.writeString(downloaded, "precompleted-content");
        final Path clientDir = Files.createTempDirectory(tempDir, "precompleted-client-");
        final ControlledAttachmentClient client = new ControlledAttachmentClient(clientDir);
        client.setNextDownload(CompletableFuture.completedFuture(downloaded));
        setField(manager, "fileClient", client);
        try {
            final Future<Path> lookup = manager.getAttachment("requested.bin");
            assertTrue(manager.copyStarted.await(5, TimeUnit.SECONDS),
                    "already-completed download callback must run the handoff on the lookup worker");
            assertTimeout(Duration.ofSeconds(2), manager::disconnectFromServer,
                    "disconnect must not wait for the handoff copy");
            Thread.sleep(200);
            assertFalse(manager.copyInterrupted,
                    "disconnect must not interrupt a committed handoff on the lookup worker");
            assertFalse(lookup.isDone(),
                    "committed lookup must remain pending until its handoff copy settles");
            manager.allowCopy.countDown();
            final Path delivered = lookup.get(5, TimeUnit.SECONDS);
            assertNotNull(delivered, "committed handoff must survive disconnect on the lookup worker");
            assertFalse(delivered.startsWith(cacheDir));
            assertEquals("precompleted-content", Files.readString(delivered));
            await().atMost(5, TimeUnit.SECONDS).until(() -> !Files.exists(cacheDir));
            assertTrue(Files.exists(delivered));
        } finally {
            manager.allowCopy.countDown();
            manager.disconnectFromServer();
        }
    }

    @Test
    void stalledDiscardDoesNotHoldLookupMonitor() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final StalledDiscardManager manager = new StalledDiscardManager("localhost", 1,
                clientSecurity(support.fullClient, limits));
        final Path cacheDir = (Path) getField(manager, "tempAttachmentPath");
        final Path deliveredRoot = (Path) getField(manager, "deliveredAttachmentPath");
        Files.writeString(cacheDir.resolve("discard.bin"), "discard-content");
        try {
            final Future<Path> lookup = manager.getAttachment("discard.bin");
            assertTrue(manager.copyStarted.await(5, TimeUnit.SECONDS));
            assertTrue(lookup.cancel(true),
                    "caller cancellation must win while the cached handoff copy is stalled");
            manager.allowCopy.countDown();
            assertTrue(manager.discardStarted.await(5, TimeUnit.SECONDS),
                    "canceled lookup must enter handoff discard after the copy settles");
            assertTrue(lookup.isDone());
            assertTimeout(Duration.ofSeconds(2),
                    () -> assertFalse(lookup.cancel(true),
                            "completed lookup cancellation must not acquire a held monitor"));
            manager.allowDiscard.countDown();
            await().atMost(5, TimeUnit.SECONDS).until(() -> directoryEmpty(deliveredRoot));
            assertTimeout(Duration.ofSeconds(2), manager::disconnectFromServer,
                    "disconnect must not wait for stalled storage I/O");
            await().atMost(5, TimeUnit.SECONDS).until(() -> !Files.exists(cacheDir));
        } finally {
            manager.allowCopy.countDown();
            manager.allowDiscard.countDown();
            manager.disconnectFromServer();
        }
    }

    private static boolean directoryEmpty(final Path directory) {
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.findAny().isEmpty();
        } catch (final IOException e) {
            return false;
        }
    }

    private static class BarrierHandoffManager extends DistributedAttachmentManager {
        private final CountDownLatch copiesStarted = new CountDownLatch(2);
        private final CountDownLatch allowCopy = new CountDownLatch(1);

        private BarrierHandoffManager(final String host, final int port,
                                      final RemoteSecurityContext security) {
            super(host, port, security);
        }

        @Override
        Path copyDeliveredResult(final Path source, final Path deliveredRoot) {
            copiesStarted.countDown();
            try {
                if (!allowCopy.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting to release handoff copies");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting to release handoff copies", e);
            }
            return super.copyDeliveredResult(source, deliveredRoot);
        }
    }

    private static final class StalledHandoffManager extends DistributedAttachmentManager {
        private final CountDownLatch copyStarted = new CountDownLatch(1);
        private final CountDownLatch allowCopy = new CountDownLatch(1);

        private StalledHandoffManager(final String host, final int port,
                                      final RemoteSecurityContext security) {
            super(host, port, security);
        }

        @Override
        Path copyDeliveredResult(final Path source, final Path deliveredRoot) {
            copyStarted.countDown();
            try {
                if (!allowCopy.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting to release handoff copy");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting to release handoff copy", e);
            }
            return super.copyDeliveredResult(source, deliveredRoot);
        }
    }

    private static class InterruptibleHandoffManager extends DistributedAttachmentManager {
        private final CountDownLatch copyStarted = new CountDownLatch(1);
        private final CountDownLatch allowCopy = new CountDownLatch(1);
        private volatile boolean copyInterrupted;

        private InterruptibleHandoffManager(final String host, final int port,
                                            final RemoteSecurityContext security) {
            super(host, port, security);
        }

        @Override
        Path copyDeliveredResult(final Path source, final Path deliveredRoot) {
            copyStarted.countDown();
            try {
                if (!allowCopy.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting to release handoff copy");
                }
            } catch (final InterruptedException e) {
                copyInterrupted = true;
                Thread.currentThread().interrupt();
                throw new IllegalStateException("handoff copy was interrupted", e);
            }
            return super.copyDeliveredResult(source, deliveredRoot);
        }
    }

    private static final class StalledDiscardManager extends DistributedAttachmentManager {
        private final CountDownLatch copyStarted = new CountDownLatch(1);
        private final CountDownLatch allowCopy = new CountDownLatch(1);
        private final CountDownLatch discardStarted = new CountDownLatch(1);
        private final CountDownLatch allowDiscard = new CountDownLatch(1);

        private StalledDiscardManager(final String host, final int port,
                                      final RemoteSecurityContext security) {
            super(host, port, security);
        }

        @Override
        Path copyDeliveredResult(final Path source, final Path deliveredRoot) {
            copyStarted.countDown();
            try {
                if (!allowCopy.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting to release handoff copy");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting to release handoff copy", e);
            }
            return super.copyDeliveredResult(source, deliveredRoot);
        }

        @Override
        void discardDeliveredResult(final Path handoff) {
            discardStarted.countDown();
            try {
                if (!allowDiscard.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting to release handoff discard");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting to release handoff discard", e);
            }
            super.discardDeliveredResult(handoff);
        }
    }

    private static final class ControlledAttachmentClient extends AttachmentTransferClient {
        private final AtomicReference<CompletableFuture<Path>> nextDownload = new AtomicReference<>();
        private final CountDownLatch downloadCalled = new CountDownLatch(1);

        private ControlledAttachmentClient(final Path tempDirectory) {
            super(tempDirectory);
        }

        @Override
        CompletableFuture<Path> download(final String name) {
            downloadCalled.countDown();
            return nextDownload.get();
        }

        private void setNextDownload(final CompletableFuture<Path> future) {
            nextDownload.set(future);
        }
    }

    @SuppressWarnings("unchecked")
    private static Object newControlledDownloadState(final AttachmentTransferClient client,
                                                     final String requestId, final String name)
            throws Exception {
        final Class<?> futureType = Class.forName(AttachmentTransferClient.class.getName()
                + "$DownloadFuture");
        final Constructor<?> futureCtor = futureType.getDeclaredConstructor(
                AttachmentTransferClient.class);
        futureCtor.setAccessible(true);
        final CompletableFuture<Path> future =
                (CompletableFuture<Path>) futureCtor.newInstance(client);
        final Class<?> stateType = Class.forName(AttachmentTransferClient.class.getName()
                + "$DownloadState");
        final Constructor<?> stateCtor = stateType.getDeclaredConstructor(
                String.class, String.class, CompletableFuture.class);
        stateCtor.setAccessible(true);
        final Object state = stateCtor.newInstance(requestId, name, future);
        setField(future, "state", state);
        return state;
    }

    private static boolean lookupHasDownload(final Future<Path> lookup) throws Exception {
        final Field lockField = lookup.getClass().getDeclaredField("lock");
        lockField.setAccessible(true);
        final Object lock = lockField.get(lookup);
        final Field downloadField = lookup.getClass().getDeclaredField("download");
        downloadField.setAccessible(true);
        synchronized (lock) {
            return downloadField.get(lookup) != null;
        }
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                final Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (final NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object getField(final Object target, final String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                final Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (final NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
