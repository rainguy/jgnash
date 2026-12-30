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

import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteProtocol;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
