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
package jgnash.engine.message;

import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import jgnash.engine.remote.RemoteCapability;
import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.engine.remote.RemoteSecurityTestSupport;
import jgnash.engine.remote.RemoteSession;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MessageBusShutdownSecurityTest {

    private static final RemoteLimits LIMITS = RemoteLimits.defaults();

    @TempDir
    static Path tempDir;

    private static RemoteSecurityTestSupport support;
    private MessageBusServer server;

    @BeforeAll
    static void beforeAll() throws Exception {
        support = RemoteSecurityTestSupport.create(tempDir.resolve("security"));
    }

    @BeforeEach
    void setUp() throws Exception {
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(LIMITS, support.busPolicy()));
        server = new MessageBusServer(RemoteSecurityTestSupport.freePort(), serverSecurity);
    }

    private static RemoteFrame shutdownFrame() {
        return new RemoteFrame('C', RemoteChannel.BUS, "shutdown-session", 1L,
                RemoteOpcodes.BUS_SHUTDOWN, new byte[0]);
    }

    @Test
    void rejectedShutdownAcknowledgementDoesNotTriggerShutdownAndAllowsRetry() throws Exception {
        final CountDownLatch invoked = new CountDownLatch(1);
        server.setShutdownHandler(invoked::countDown);

        final FakeShutdownSession rejected = new FakeShutdownSession(false, false);
        server.processFrame(rejected, shutdownFrame());
        assertTrue(rejected.attempted.await(3, TimeUnit.SECONDS));
        Thread.sleep(250L);
        assertEquals(1L, invoked.getCount(),
                "an acknowledgement that was not queued must not trigger shutdown");

        final FakeShutdownSession accepted = new FakeShutdownSession(true, false);
        server.processFrame(accepted, shutdownFrame());
        assertTrue(accepted.attempted.await(3, TimeUnit.SECONDS));
        assertTrue(invoked.await(3, TimeUnit.SECONDS),
                "a later confirmed acknowledgement must still be able to trigger shutdown");
    }

    @Test
    void delayedShutdownAcknowledgementTriggersShutdownOnlyAfterBoundedWriteCompletes() throws Exception {
        final CountDownLatch invoked = new CountDownLatch(1);
        server.setShutdownHandler(invoked::countDown);

        final FakeShutdownSession delayed = new FakeShutdownSession(true, true);
        server.processFrame(delayed, shutdownFrame());
        assertTrue(delayed.attempted.await(3, TimeUnit.SECONDS));
        assertTrue(delayed.timeoutMillis.get() > 0L
                        && delayed.timeoutMillis.get() <= LIMITS.handshakeTimeoutMillis(),
                "shutdown acknowledgement write must be bounded");
        Thread.sleep(250L);
        assertEquals(1L, invoked.getCount(),
                "shutdown must wait until the delayed acknowledgement write settles");

        delayed.releaseWrite.countDown();
        assertTrue(invoked.await(3, TimeUnit.SECONDS),
                "shutdown must trigger once the acknowledgement write completes");
    }

    private static final class FakeShutdownSession implements RemoteSession {
        private final boolean acknowledged;
        private final boolean delay;
        private final CountDownLatch attempted = new CountDownLatch(1);
        private final CountDownLatch releaseWrite = new CountDownLatch(1);
        private final AtomicLong timeoutMillis = new AtomicLong(-1L);

        private FakeShutdownSession(final boolean acknowledged, final boolean delay) {
            this.acknowledged = acknowledged;
            this.delay = delay;
        }

        @Override
        public String getSessionId() {
            return "shutdown-session";
        }

        @Override
        public String getPrincipal() {
            return "SHUTDOWN_CLIENT";
        }

        @Override
        public Set<RemoteCapability> getCapabilities() {
            return Set.of(RemoteCapability.BUS, RemoteCapability.SHUTDOWN);
        }

        @Override
        public X509Certificate getPeerCertificate() {
            return null;
        }

        @Override
        public RemoteChannel getChannel() {
            return RemoteChannel.BUS;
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
            attempted.countDown();
            if (!acknowledged) {
                throw new RemoteSecurityException("Outbound remote frame queue is full");
            }
        }

        @Override
        public boolean sendFlowControlled(final String opcode, final byte[] payload, final long timeoutMillis,
                                          final BooleanSupplier cancelled)
                throws RemoteSecurityException, InterruptedException {
            this.timeoutMillis.set(timeoutMillis);
            attempted.countDown();
            if (delay && !releaseWrite.await(5, TimeUnit.SECONDS)) {
                return false;
            }
            return acknowledged;
        }

        @Override
        public void requireCapability(final RemoteCapability capability) throws RemoteSecurityException {
            if (!getCapabilities().contains(capability)) {
                throw new RemoteSecurityException("Missing capability");
            }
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
}
