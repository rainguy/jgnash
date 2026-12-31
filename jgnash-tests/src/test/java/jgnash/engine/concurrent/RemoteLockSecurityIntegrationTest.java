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
package jgnash.engine.concurrent;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import jgnash.engine.remote.RemoteCapability;
import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteClientConnection;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteLockSecurityIntegrationTest {

    private static RemoteSecurityTestSupport support;
    private static RemoteLimits limits;

    @TempDir
    static Path tempDir;

    private DistributedLockServer server;
    private int port;

    @BeforeAll
    static void beforeAll() throws Exception {
        support = RemoteSecurityTestSupport.create(tempDir.resolve("security"));
        limits = RemoteLimits.builder()
                .maxLockWaitSeconds(1)
                .maxLockPendingRequests(8)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
    }

    @BeforeEach
    void setUp() throws Exception {
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(limits, support.lockPolicy()));
        port = RemoteSecurityTestSupport.freePort();
        server = new DistributedLockServer(port, serverSecurity);
        assertTrue(server.startServer());
    }

    @AfterEach
    void tearDown() {
        server.stopServer();
    }

    private RemoteSecurityContext clientSecurity(final RemoteSecurityTestSupport.Identity identity)
            throws Exception {
        return RemoteSecurityContext.client(support.clientConfig(identity, limits));
    }

    private final class RawLockSession implements AutoCloseable {
        private final RemoteSecurityTestSupport.RawTlsClient raw;
        private final String sessionId;
        private long sequence;

        private RawLockSession(final RemoteSecurityTestSupport.Identity identity) throws Exception {
            Thread.sleep(10L);
            raw = new RemoteSecurityTestSupport.RawTlsClient("localhost", port,
                    support.sslContext(identity, support.clientTrustStore, "TLSv1.3"));
            raw.send(RemoteProtocol.encodeHello(RemoteChannel.LOCK, RemoteProtocol.newToken()));
            final String welcome = raw.readLine();
            assertNotNull(welcome);
            sessionId = RemoteProtocol.parseWelcome(welcome).sessionId();
        }

        private String sendLock(final String requestId, final String action, final String lockId,
                                final String threadId, final String type) throws Exception {
            sequence++;
            final String payload = requestId + ' ' + action + ' ' + RemoteProtocol.encodeBase64Url(lockId)
                    + ' ' + threadId + ' ' + type;
            return sendPayload(payload);
        }

        private void sendLockAsync(final String requestId, final String action, final String lockId,
                                   final String threadId, final String type) throws Exception {
            sequence++;
            final String payload = requestId + ' ' + action + ' ' + RemoteProtocol.encodeBase64Url(lockId)
                    + ' ' + threadId + ' ' + type;
            raw.send(RemoteProtocol.encodeFrame(new RemoteFrame('C', RemoteChannel.LOCK, sessionId, sequence,
                    RemoteOpcodes.LOCK, RemoteProtocol.payloadUtf8(payload)), limits.maxMessageBytes()));
        }

        private String sendPayload(final String payload) throws Exception {
            raw.send(RemoteProtocol.encodeFrame(new RemoteFrame('C', RemoteChannel.LOCK, sessionId, sequence,
                    RemoteOpcodes.LOCK, RemoteProtocol.payloadUtf8(payload)), limits.maxMessageBytes()));
            final String line = raw.readLine();
            assertNotNull(line, "expected a lock result frame");
            final RemoteFrame frame = RemoteProtocol.decodeFrame(line, limits.maxFrameBytes(),
                    limits.maxMessageBytes());
            assertEquals(RemoteOpcodes.LOCK_RESULT, frame.opcode());
            return RemoteProtocol.decodeUtf8(frame.payload(), limits.maxMessageBytes());
        }

        private void sendMalformed(final String payload) throws Exception {
            sequence++;
            raw.send(RemoteProtocol.encodeFrame(new RemoteFrame('C', RemoteChannel.LOCK, sessionId, sequence,
                    RemoteOpcodes.LOCK, RemoteProtocol.payloadUtf8(payload)), limits.maxMessageBytes()));
        }

        private void assertClosed() {
            assertTrue(raw.isClosedByPeer(), "server must close the connection");
        }

        @Override
        public void close() {
            raw.close();
        }
    }

    @Test
    void rawLockRequestsAreBoundToSessionAndSessionCloseReleasesLocks() throws Exception {
        final RawLockSession first = new RawLockSession(support.lockOnlyClient);
        final RawLockSession second = new RawLockSession(support.lockOnlyClient);
        try {
            assertEquals("req-1 OK",
                    first.sendLock("req-1", "LOCK", "shared-lock", "1", "READ"));
            // Another authenticated session cannot release this session's lock
            assertEquals("req-2 ERROR",
                    second.sendLock("req-2", "UNLOCK", "shared-lock", "1", "READ"));
            // The held read lock blocks an exclusive writer until it times out
            assertEquals("req-3 TIMEOUT",
                    second.sendLock("req-3", "LOCK", "shared-lock", "1", "WRITE"));

            first.close();
            Thread.sleep(300L);

            String result = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                result = second.sendLock("req-" + (4 + attempt), "LOCK", "shared-lock", "1", "WRITE");
                if (result.endsWith(" OK")) {
                    break;
                }
            }
            assertNotNull(result);
            assertTrue(result.endsWith(" OK"), "session close must release held locks");
            assertTrue(second.sendLock("req-8", "UNLOCK", "shared-lock", "1", "WRITE").endsWith(" OK"));
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void disconnectWhileWaitingCancelsPendingAcquisition() throws Exception {
        final RawLockSession holder = new RawLockSession(support.lockOnlyClient);
        final RawLockSession waiter = new RawLockSession(support.lockOnlyClient);
        final RawLockSession third = new RawLockSession(support.lockOnlyClient);
        try {
            assertEquals("req-1 OK", holder.sendLock("req-1", "LOCK", "pending-lock", "1", "WRITE"));
            waiter.sendLockAsync("req-2", "LOCK", "pending-lock", "1", "WRITE");
            Thread.sleep(150L);
            waiter.close();
            assertEquals("req-3 OK", holder.sendLock("req-3", "UNLOCK", "pending-lock", "1", "WRITE"));
            final String result = third.sendLock("req-4", "LOCK", "pending-lock", "1", "WRITE");
            assertTrue(result.endsWith(" OK"), "disconnected waiter must not retain a pending grant: " + result);
            assertTrue(third.sendLock("req-5", "UNLOCK", "pending-lock", "1", "WRITE").endsWith(" OK"));
        } finally {
            holder.close();
            waiter.close();
            third.close();
        }
    }

    @Test
    void inProcessManagerSharesRegistryWithRemoteSessions() throws Exception {
        final LockManager inProcess = server.getInProcessLockManager();
        final ReentrantReadWriteLock lock = inProcess.getLock("engine-lock");
        try (RawLockSession remote = new RawLockSession(support.lockOnlyClient)) {
            lock.writeLock().lock();
            try {
                assertEquals("req-1 TIMEOUT",
                        remote.sendLock("req-1", "LOCK", "engine-lock", "1", "WRITE"));
            } finally {
                lock.writeLock().unlock();
            }
            assertEquals("req-2 OK",
                    remote.sendLock("req-2", "LOCK", "engine-lock", "1", "WRITE"));
            assertEquals("req-3 OK",
                    remote.sendLock("req-3", "UNLOCK", "engine-lock", "1", "WRITE"));
        }
    }

    @Test
    void lockChannelRequiresLockCapability() throws Exception {
        final DistributedLockManager busOnly =
                new DistributedLockManager("localhost", port, clientSecurity(support.busOnlyClient));
        assertFalse(busOnly.connectToServer());
        busOnly.disconnectFromServer();

        final DistributedLockManager allowed =
                new DistributedLockManager("localhost", port, clientSecurity(support.lockOnlyClient));
        try {
            assertTrue(allowed.connectToServer());
        } finally {
            allowed.disconnectFromServer();
        }
    }

    @Test
    void releasesUseSeparateBoundedPathAndProgressWhenAcquisitionsAreSaturated() throws Exception {
        try (RawLockSession holder = new RawLockSession(support.lockOnlyClient);
             RawLockSession other = new RawLockSession(support.lockOnlyClient)) {
            assertEquals("req-1 OK",
                    holder.sendLock("req-1", "LOCK", "release-progress", "1", "WRITE"));
            final Semaphore acquireSlots = semaphoreField("pendingRequests");
            final Semaphore releaseSlots = semaphoreField("pendingReleases");
            int heldAcquire = 0;
            while (acquireSlots.tryAcquire()) {
                heldAcquire++;
            }
            int heldRelease = 0;
            try {
                assertEquals("req-2 BUSY",
                        other.sendLock("req-2", "LOCK", "other-lock", "1", "WRITE"),
                        "exhausted acquisition permits must reject new LOCK work");

                while (releaseSlots.tryAcquire()) {
                    heldRelease++;
                }
                assertEquals("req-3 BUSY",
                        holder.sendLock("req-3", "UNLOCK", "release-progress", "1", "WRITE"),
                        "exhausted release permits must bound UNLOCK work");
                final LockRegistry registry = registryField();
                assertEquals(LockRegistry.Result.TIMEOUT,
                        registry.acquire("release-progress", "probe", true, 0L),
                        "rejected UNLOCK must not release the held lock");

                releaseSlots.release();
                heldRelease--;
                assertEquals("req-4 OK",
                        holder.sendLock("req-4", "UNLOCK", "release-progress", "1", "WRITE"),
                        "UNLOCK must progress with release capacity while acquisitions remain exhausted");
                assertEquals(LockRegistry.Result.OK,
                        registry.acquire("release-progress", "probe", true, 0L),
                        "successful release must free the lock");
                assertTrue(registry.release("release-progress", "probe", true));
            } finally {
                if (heldRelease > 0) {
                    releaseSlots.release(heldRelease);
                }
                if (heldAcquire > 0) {
                    acquireSlots.release(heldAcquire);
                }
            }
        }
    }

    @Test
    void productionLockManagerRetriesTransientBusyUnlock() throws Exception {
        final DistributedLockManager manager =
                new DistributedLockManager("localhost", port, clientSecurity(support.lockOnlyClient));
        assertTrue(manager.connectToServer());
        final Semaphore releaseSlots = semaphoreField("pendingReleases");
        int heldRelease = 0;
        try {
            final ReentrantReadWriteLock lock = manager.getLock("manager-retry-unlock");
            lock.writeLock().lock();
            while (releaseSlots.tryAcquire()) {
                heldRelease++;
            }
            final Semaphore slots = releaseSlots;
            final Thread releaser = new Thread(() -> {
                try {
                    Thread.sleep(150L);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                slots.release();
            }, "lock-busy-retry-release");
            releaser.start();
            lock.writeLock().unlock();
            releaser.join(3000L);
            assertFalse(lock.isWriteLocked(), "local lock must be released after retried unlock");
            assertNotNull(connectionField(manager), "successful retried unlock must keep the session usable");
            final LockRegistry registry = registryField();
            await().atMost(5, TimeUnit.SECONDS).until(
                    () -> registry.acquire("manager-retry-unlock", "probe", true, 0L)
                            == LockRegistry.Result.OK);
            assertTrue(registry.release("manager-retry-unlock", "probe", true));
            heldRelease--;
        } finally {
            if (heldRelease > 0) {
                releaseSlots.release(heldRelease);
            }
            manager.disconnectFromServer();
        }
    }

    @Test
    void productionLockManagerInvalidatesSessionOnTerminalUnlockFailure() throws Exception {
        final DistributedLockManager manager =
                new DistributedLockManager("localhost", port, clientSecurity(support.lockOnlyClient));
        assertTrue(manager.connectToServer());
        final Semaphore releaseSlots = semaphoreField("pendingReleases");
        int heldRelease = 0;
        try {
            final ReentrantReadWriteLock lock = manager.getLock("manager-terminal-unlock");
            lock.writeLock().lock();
            while (releaseSlots.tryAcquire()) {
                heldRelease++;
            }
            final IllegalStateException failure =
                    assertThrows(IllegalStateException.class, lock.writeLock()::unlock);
            assertTrue(failure.getMessage().contains("BUSY"));
            assertFalse(lock.isWriteLocked(),
                    "local lock must be released even when the remote release fails terminally");
            assertNull(connectionField(manager),
                    "terminal unlock failure must invalidate the lock session");
            final LockRegistry registry = registryField();
            await().atMost(5, TimeUnit.SECONDS).until(
                    () -> registry.acquire("manager-terminal-unlock", "probe", true, 0L)
                            == LockRegistry.Result.OK);
            assertTrue(registry.release("manager-terminal-unlock", "probe", true));
        } finally {
            if (heldRelease > 0) {
                releaseSlots.release(heldRelease);
            }
            manager.disconnectFromServer();
        }
    }

    @Test
    void productionLockManagerInvalidatesSessionOnInterruptedAcquisition() throws Exception {
        try (RawLockSession holder = new RawLockSession(support.lockOnlyClient)) {
            assertEquals("req-1 OK",
                    holder.sendLock("req-1", "LOCK", "interrupted-lock", "1", "READ"));
            final DistributedLockManager manager =
                    new DistributedLockManager("localhost", port, clientSecurity(support.lockOnlyClient));
            assertTrue(manager.connectToServer());
            try {
                final ReentrantReadWriteLock lock = manager.getLock("interrupted-lock");
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                final Thread waiter = new Thread(() -> {
                    try {
                        lock.writeLock().lock();
                    } catch (final Throwable t) {
                        failure.set(t);
                    }
                }, "lock-interrupted-acquire");
                waiter.start();
                Thread.sleep(150L);
                waiter.interrupt();
                waiter.join(3000L);
                assertFalse(waiter.isAlive());
                assertTrue(failure.get() instanceof IllegalStateException,
                        "interrupted acquisition must fail explicitly: " + failure.get());
                assertFalse(lock.isWriteLocked());
                assertNull(connectionField(manager),
                        "an indeterminate acquisition must invalidate the lock session");
                assertEquals("req-2 OK",
                        holder.sendLock("req-2", "UNLOCK", "interrupted-lock", "1", "READ"));
                final LockRegistry registry = registryField();
                await().atMost(5, TimeUnit.SECONDS).until(
                        () -> registry.acquire("interrupted-lock", "probe", true, 0L)
                                == LockRegistry.Result.OK);
                assertTrue(registry.release("interrupted-lock", "probe", true));
            } finally {
                manager.disconnectFromServer();
            }
        }
    }

    @Test
    void serverBoundsRemoteLockNamesAndReclaimsIdleEntries() throws Exception {
        server.stopServer();
        final RemoteLimits bounded = RemoteLimits.builder()
                .maxLockWaitSeconds(1)
                .maxLockPendingRequests(8)
                .maxLockEntriesPerSession(1)
                .maxLockEntriesTotal(2)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(bounded, support.lockPolicy()));
        server = new DistributedLockServer(port, serverSecurity);
        assertTrue(server.startServer());
        try (RawLockSession first = new RawLockSession(support.lockOnlyClient);
             RawLockSession second = new RawLockSession(support.lockOnlyClient);
             RawLockSession third = new RawLockSession(support.lockOnlyClient)) {
            assertEquals("req-1 OK", first.sendLock("req-1", "LOCK", "lock-a", "1", "WRITE"));
            assertEquals("req-2 BUSY", first.sendLock("req-2", "LOCK", "lock-b", "1", "WRITE"),
                    "per-session active lock names must be bounded");
            assertEquals("req-1 OK", second.sendLock("req-1", "LOCK", "lock-b", "1", "WRITE"));
            assertEquals("req-1 BUSY", third.sendLock("req-1", "LOCK", "lock-c", "1", "WRITE"),
                    "total active lock entries must be bounded");
            assertEquals(2, registryField().trackedLocks());
            assertEquals("req-3 OK", first.sendLock("req-3", "UNLOCK", "lock-a", "1", "WRITE"));
            await().atMost(5, TimeUnit.SECONDS).until(() -> registryField().trackedLocks() == 1);
            assertEquals("req-4 OK", first.sendLock("req-4", "LOCK", "lock-a", "1", "WRITE"));
            first.close();
            second.close();
            await().atMost(5, TimeUnit.SECONDS).until(() -> registryField().trackedLocks() == 0);
        }
    }

    @Test
    void serverBoundsRemoteLockOwnersAndHolds() throws Exception {
        server.stopServer();
        final RemoteLimits bounded = RemoteLimits.builder()
                .maxLockWaitSeconds(1)
                .maxLockPendingRequests(8)
                .maxLockOwnersPerSession(1)
                .maxLockOwnersTotal(2)
                .maxLockHoldsPerOwner(2)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(bounded, support.lockPolicy()));
        server = new DistributedLockServer(port, serverSecurity);
        assertTrue(server.startServer());
        try (RawLockSession first = new RawLockSession(support.lockOnlyClient);
             RawLockSession second = new RawLockSession(support.lockOnlyClient);
             RawLockSession third = new RawLockSession(support.lockOnlyClient)) {
            assertEquals("req-1 OK", first.sendLock("req-1", "LOCK", "lock-a", "1", "WRITE"));
            assertEquals("req-2 BUSY", first.sendLock("req-2", "LOCK", "lock-b", "2", "WRITE"),
                    "a session must not register unbounded live lock owners");
            assertEquals("req-1 OK", second.sendLock("req-1", "LOCK", "lock-b", "1", "WRITE"));
            assertEquals("req-1 BUSY", third.sendLock("req-1", "LOCK", "lock-c", "1", "WRITE"),
                    "total live lock owners must be bounded");
            assertEquals(2, registryField().trackedOwners());
            assertEquals(2, registryField().trackedSessions());

            assertEquals("req-3 OK", first.sendLock("req-3", "LOCK", "lock-a", "1", "WRITE"));
            assertEquals("req-4 BUSY", first.sendLock("req-4", "LOCK", "lock-a", "1", "WRITE"),
                    "per-owner held lock depth must be bounded");
            assertEquals("req-5 OK", first.sendLock("req-5", "UNLOCK", "lock-a", "1", "WRITE"));
            assertEquals("req-6 OK", first.sendLock("req-6", "LOCK", "lock-a", "1", "WRITE"));
            assertEquals("req-7 OK", first.sendLock("req-7", "UNLOCK", "lock-a", "1", "WRITE"));
            assertEquals("req-8 OK", first.sendLock("req-8", "UNLOCK", "lock-a", "1", "WRITE"));
            assertEquals("req-2 OK", second.sendLock("req-2", "UNLOCK", "lock-b", "1", "WRITE"));
            first.close();
            second.close();
            await().atMost(5, TimeUnit.SECONDS).until(() -> registryField().trackedOwners() == 0);
            await().atMost(5, TimeUnit.SECONDS).until(() -> registryField().trackedLocks() == 0);
        }
    }

    @Test
    void unconfirmedOrFailedIdentityFenceRetainsClosedSessionLocks() throws Exception {
        final AtomicInteger fences = new AtomicInteger();
        final AtomicReference<Runnable> confirmed = new AtomicReference<>();
        final AtomicReference<Consumer<Throwable>> failed = new AtomicReference<>();
        server.setIdentityFence((fingerprint, confirm, fail) -> {
            fences.incrementAndGet();
            confirmed.set(confirm);
            failed.set(fail);
        });
        final RawLockSession holder = new RawLockSession(support.lockOnlyClient);
        final RawLockSession second = new RawLockSession(support.lockOnlyClient);
        try {
            assertEquals("req-1 OK", holder.sendLock("req-1", "LOCK", "fence-lock", "1", "WRITE"));
            holder.close();
            await().atMost(5, TimeUnit.SECONDS).until(() -> fences.get() == 1);
            assertNotNull(confirmed.get(), "closing the session must invoke the identity fence");
            assertNotNull(failed.get());
            assertEquals("req-2 TIMEOUT",
                    second.sendLock("req-2", "LOCK", "fence-lock", "1", "WRITE"),
                    "closed session locks must remain held until the identity fence confirms");

            failed.get().accept(new IOException("simulated fence timeout"));
            assertEquals("req-3 TIMEOUT",
                    second.sendLock("req-3", "LOCK", "fence-lock", "1", "WRITE"),
                    "a failed or timed-out fence must retain closed session locks (fail closed)");

            confirmed.get().run();
            String acquired = null;
            for (int attempt = 0; attempt < 5; attempt++) {
                acquired = second.sendLock("req-" + (4 + attempt), "LOCK", "fence-lock", "1", "WRITE");
                if (acquired.endsWith(" OK")) {
                    break;
                }
                Thread.sleep(100L);
            }
            assertTrue(acquired != null && acquired.endsWith(" OK"),
                    "confirmed fence must release the closed session locks: " + acquired);
            assertTrue(second.sendLock("req-9", "UNLOCK", "fence-lock", "1", "WRITE").endsWith(" OK"));
        } finally {
            holder.close();
            second.close();
        }
    }

    @Test
    void serverShutdownRoutesSessionReleaseThroughIdentityFence() throws Exception {
        final AtomicInteger fences = new AtomicInteger();
        final AtomicReference<Runnable> confirmed = new AtomicReference<>();
        server.setIdentityFence((fingerprint, confirm, fail) -> {
            fences.incrementAndGet();
            confirmed.set(confirm);
        });
        final RawLockSession holder = new RawLockSession(support.lockOnlyClient);
        try {
            assertEquals("req-1 OK",
                    holder.sendLock("req-1", "LOCK", "shutdown-fence-lock", "1", "WRITE"));
            server.stopServer();
            assertEquals(1, fences.get(),
                    "server shutdown must route remaining sessions through the identity fence once");
            final Runnable confirm = confirmed.get();
            assertNotNull(confirm,
                    "server shutdown must wait for the identity fence before releasing closed session locks");
            final ReentrantReadWriteLock lock =
                    server.getInProcessLockManager().getLock("shutdown-fence-lock");
            final AtomicBoolean acquiredBeforeConfirm = new AtomicBoolean(false);
            final AtomicReference<Throwable> beforeConfirmFailure = new AtomicReference<>();
            final Thread waiter = new Thread(() -> {
                try {
                    lock.writeLock().lock();
                    acquiredBeforeConfirm.set(true);
                    lock.writeLock().unlock();
                } catch (final Throwable t) {
                    beforeConfirmFailure.set(t);
                }
            }, "shutdown-fence-waiter");
            waiter.start();
            waiter.join(4_000L);
            assertFalse(waiter.isAlive(), "in-process waiter must time out while the fence is unconfirmed");
            assertFalse(acquiredBeforeConfirm.get(),
                    "shutdown must not expose closed session locks while the backend fence is unconfirmed");
            assertTrue(beforeConfirmFailure.get() instanceof IllegalStateException
                            && beforeConfirmFailure.get().getMessage().contains("TIMEOUT"),
                    "in-process waiter must observe the retained lock: " + beforeConfirmFailure.get());
            confirm.run();
            lock.writeLock().lock();
            try {
                assertFalse(Thread.currentThread().isInterrupted());
            } finally {
                lock.writeLock().unlock();
            }
        } finally {
            holder.close();
        }
    }

    @Test
    void disconnectDuringStalledHandshakePreventsGenerationInstallation() throws Exception {
        final RemoteLimits stallLimits = RemoteLimits.builder()
                .handshakeTimeoutMillis(5_000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .maxLockWaitSeconds(1)
                .build();
        try (ServerSocket stalling = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            final CountDownLatch accepted = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final Thread acceptor = new Thread(() -> {
                try (Socket socket = stalling.accept()) {
                    accepted.countDown();
                    release.await(10, TimeUnit.SECONDS);
                } catch (final IOException | InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "stalled-lock-handshake");
            acceptor.setDaemon(true);
            acceptor.start();

            final RemoteSecurityContext clientContext =
                    RemoteSecurityContext.client(support.clientConfig(support.lockOnlyClient, stallLimits));
            final DistributedLockManager manager = new DistributedLockManager(
                    "127.0.0.1", stalling.getLocalPort(), clientContext);
            final AtomicBoolean result = new AtomicBoolean(true);
            final CountDownLatch done = new CountDownLatch(1);
            final Thread connector = new Thread(() -> {
                try {
                    result.set(manager.connectToServer());
                } finally {
                    done.countDown();
                }
            }, "stalled-lock-connect");
            connector.start();
            assertTrue(accepted.await(5, TimeUnit.SECONDS), "TCP connection must reach the stalled peer");
            final long start = System.nanoTime();
            manager.disconnectFromServer();
            assertTrue(done.await(3, TimeUnit.SECONDS),
                    "disconnectFromServer must abort a handshake stalled before TLS/hello");
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3_000L,
                    "disconnect must not wait for the full handshake timeout");
            assertFalse(result.get(), "a disconnected manager must refuse the stalled connection");
            assertNull(connectionField(manager));
            Thread.sleep(200L);
            assertNull(connectionField(manager),
                    "a handshake that completes after disconnect must never be installed");
            connector.join(1_000L);
            release.countDown();
            acceptor.join(3_000L);
        }
    }

    @Test
    void disconnectBetweenPendingRegistrationAndTransportStartRetiresGeneration() throws Exception {
        final RemoteSecurityContext clientContext = clientSecurity(support.lockOnlyClient);
        final CountDownLatch hookEntered = new CountDownLatch(1);
        final CountDownLatch releaseHook = new CountDownLatch(1);
        final DistributedLockManager manager = new DistributedLockManager("localhost", port, clientContext) {
            @Override
            void beforeConnectTransport(final RemoteClientConnection connection) {
                hookEntered.countDown();
                try {
                    releaseHook.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        final AtomicBoolean connectResult = new AtomicBoolean(true);
        final CountDownLatch done = new CountDownLatch(1);
        final Thread connector = new Thread(() -> {
            try {
                connectResult.set(manager.connectToServer());
            } finally {
                done.countDown();
            }
        }, "retired-before-transport-connect");
        connector.setDaemon(true);
        connector.start();
        assertTrue(hookEntered.await(5, TimeUnit.SECONDS));
        manager.disconnectFromServer();
        releaseHook.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS),
                "connect must return promptly after retirement before transport startup");
        assertFalse(connectResult.get(), "retired pending generation must not connect");
        assertNull(connectionField(manager));
        Thread.sleep(250L);
        assertEquals(0, sessionCount(),
                "retired pending generation must never start a transport or create a server session");
        manager.disconnectFromServer();
    }

    private int sessionCount() throws Exception {
        final Field field = DistributedLockServer.class.getDeclaredField("sessions");
        field.setAccessible(true);
        return ((java.util.Map<?, ?>) field.get(server)).size();
    }

    @Test
    void lockManagerBindsPendingAndInvalidationToConnectionGeneration() throws Exception {
        final DistributedLockManager manager =
                new DistributedLockManager("localhost", port, clientSecurity(support.lockOnlyClient));
        final AtomicInteger fenceCalls = new AtomicInteger();
        manager.setInvalidationFence(fenceCalls::incrementAndGet);
        try {
            assertTrue(manager.connectToServer());
            final Object firstGeneration = connectionField(manager);
            assertNotNull(firstGeneration);
            assertTrue(manager.connectToServer(), "connecting while already connected must be idempotent");
            assertSame(firstGeneration, connectionField(manager),
                    "idempotent connect must keep the same live connection generation");

            final ReentrantReadWriteLock lock = manager.getLock("generation-lock");
            lock.writeLock().lock();
            lock.writeLock().unlock();

            manager.disconnectFromServer();
            Thread.sleep(250L);
            assertEquals(0, fenceCalls.get(),
                    "an orderly disconnect must not trigger the unexpected-close fence");

            assertTrue(manager.connectToServer());
            final Object secondGeneration = connectionField(manager);
            assertNotNull(secondGeneration);
            assertNotSame(firstGeneration, secondGeneration);

            invokeHandleGenerationClosed(manager, firstGeneration);
            assertSame(secondGeneration, connectionField(manager),
                    "a stale generation close must not invalidate the replacement connection");
            assertEquals(0, fenceCalls.get(),
                    "a stale generation close must not fence the active connection");
            lock.writeLock().lock();
            lock.writeLock().unlock();

            server.stopServer();
            await().atMost(5, TimeUnit.SECONDS).until(() -> fenceCalls.get() == 1);
            assertEquals(1, fenceCalls.get(),
                    "unexpected close of the active generation must trigger the fence exactly once");
            assertNull(connectionField(manager));
            invokeHandleGenerationClosed(manager, secondGeneration);
            assertEquals(1, fenceCalls.get(), "the fence must run at most once per generation");
        } finally {
            manager.disconnectFromServer();
        }
    }

    private static void invokeHandleGenerationClosed(final DistributedLockManager manager,
                                                     final Object generation) throws Exception {
        final Method method = DistributedLockManager.class.getDeclaredMethod(
                "handleGenerationClosed", generation.getClass());
        method.setAccessible(true);
        method.invoke(manager, generation);
    }

    private static Object connectionField(final DistributedLockManager manager) throws Exception {
        final Field field = DistributedLockManager.class.getDeclaredField("connection");
        field.setAccessible(true);
        return field.get(manager);
    }

    private Semaphore semaphoreField(final String name) throws Exception {
        final Field field = DistributedLockServer.class.getDeclaredField(name);
        field.setAccessible(true);
        return (Semaphore) field.get(server);
    }

    private LockRegistry registryField() throws Exception {
        final Field field = DistributedLockServer.class.getDeclaredField("registry");
        field.setAccessible(true);
        return (LockRegistry) field.get(server);
    }

    @Test
    void undeliverableGrantReplyIsRolledBackWithoutWaitingForSessionDisconnect() throws Exception {
        final CountDownLatch firstClosed = new CountDownLatch(1);
        final RejectedGrantSession failing = new RejectedGrantSession("failing-grant-session", firstClosed);
        server.processFrame(failing, lockFrame("req-1", "LOCK", "grant-lock", "1", "WRITE"));
        assertTrue(firstClosed.await(5, TimeUnit.SECONDS),
                "failed grant reply must close the session instead of leaving it open");

        final CollectingLockSession second = new CollectingLockSession("second-grant-session");
        server.processFrame(second, lockFrame("req-2", "LOCK", "grant-lock", "1", "WRITE"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> second.reply.get() != null);
        assertEquals("req-2 OK", second.reply.get(),
                "rolled-back grant must let another owner acquire without waiting for client disconnect");

        second.reply.set(null);
        server.processFrame(second, lockFrame("req-3", "UNLOCK", "grant-lock", "1", "WRITE"));
        await().atMost(5, TimeUnit.SECONDS).until(() -> second.reply.get() != null);
        assertEquals("req-3 OK", second.reply.get());
    }

    private static RemoteFrame lockFrame(final String requestId, final String action, final String lockId,
                                         final String threadId, final String type) {
        final String payload = requestId + ' ' + action + ' ' + RemoteProtocol.encodeBase64Url(lockId)
                + ' ' + threadId + ' ' + type;
        return new RemoteFrame('C', RemoteChannel.LOCK, "client-session", 1L, RemoteOpcodes.LOCK,
                RemoteProtocol.payloadUtf8(payload));
    }

    private static final class RejectedGrantSession implements RemoteSession {
        private final String sessionId;
        private final CountDownLatch closed;

        private RejectedGrantSession(final String sessionId, final CountDownLatch closed) {
            this.sessionId = sessionId;
            this.closed = closed;
        }

        @Override
        public String getSessionId() {
            return sessionId;
        }

        @Override
        public String getPrincipal() {
            return "LOCK_CLIENT";
        }

        @Override
        public Set<RemoteCapability> getCapabilities() {
            return Set.of(RemoteCapability.LOCK);
        }

        @Override
        public X509Certificate getPeerCertificate() {
            return null;
        }

        @Override
        public RemoteChannel getChannel() {
            return RemoteChannel.LOCK;
        }

        @Override
        public String getRemoteAddress() {
            return "127.0.0.1";
        }

        @Override
        public boolean isOpen() {
            return closed.getCount() > 0;
        }

        @Override
        public void send(final String opcode, final byte[] payload) throws RemoteSecurityException {
            throw new RemoteSecurityException("Outbound remote frame queue is full");
        }

        @Override
        public void requireCapability(final RemoteCapability capability) {
            // fake session is pre-authorized
        }

        @Override
        public void failProtocol(final String reason) {
            // no-op
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }

    private static final class CollectingLockSession implements RemoteSession {
        private final String sessionId;
        private final AtomicReference<String> reply = new AtomicReference<>();

        private CollectingLockSession(final String sessionId) {
            this.sessionId = sessionId;
        }

        @Override
        public String getSessionId() {
            return sessionId;
        }

        @Override
        public String getPrincipal() {
            return "LOCK_CLIENT";
        }

        @Override
        public Set<RemoteCapability> getCapabilities() {
            return Set.of(RemoteCapability.LOCK);
        }

        @Override
        public X509Certificate getPeerCertificate() {
            return null;
        }

        @Override
        public RemoteChannel getChannel() {
            return RemoteChannel.LOCK;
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
            assertEquals(RemoteOpcodes.LOCK_RESULT, opcode);
            reply.set(RemoteProtocol.decodeUtf8(payload, limits.maxMessageBytes()));
        }

        @Override
        public void requireCapability(final RemoteCapability capability) {
            // fake session is pre-authorized
        }

        @Override
        public void failProtocol(final String reason) {
            // no-op
        }

        @Override
        public void close() {
            // no-op
        }
    }

    @Test
    void malformedLockPayloadsAreRejected() throws Exception {
        final String encoded = RemoteProtocol.encodeBase64Url("lock-id");
        final String[] invalidPayloads = {
                "req-1 LOCK " + encoded + " 1",
                "req-1 DESTROY " + encoded + " 1 READ",
                "req-1 LOCK " + encoded + " abc READ",
                "req-1 LOCK " + encoded + " 1 BOGUS",
                "req-1 LOCK " + encoded + " 1 READ extra",
                "bad$id LOCK " + encoded + " 1 READ",
                "req-1 LOCK !!!not-base64!!! 1 READ",
                "req-1 LOCK " + RemoteProtocol.encodeBase64Url("\u0001bad") + " 1 READ",
                "req-1 LOCK " + RemoteProtocol.encodeBase64Url("a".repeat(513)) + " 1 READ"
        };
        for (final String payload : invalidPayloads) {
            try (RawLockSession session = new RawLockSession(support.lockOnlyClient)) {
                session.sendMalformed(payload);
                session.assertClosed();
            }
        }
    }
}
