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
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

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

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @Test
    void indeterminateShutdownAcknowledgementFencesSessionWithoutShutdown() throws Exception {
        final CountDownLatch invoked = new CountDownLatch(1);
        server.setShutdownHandler(invoked::countDown);

        final FakeShutdownSession indeterminate =
                new FakeShutdownSession(RemoteSession.FlowWriteResult.INDETERMINATE, false);
        server.processFrame(indeterminate, shutdownFrame());
        assertTrue(indeterminate.attempted.await(3, TimeUnit.SECONDS));
        assertTrue(indeterminate.closed.await(3, TimeUnit.SECONDS),
                "an indeterminate acknowledgement must fence and close the session");
        Thread.sleep(250L);
        assertEquals(1L, invoked.getCount(),
                "an indeterminate acknowledgement must not trigger shutdown");

        server.processFrame(indeterminate, shutdownFrame());
        Thread.sleep(150L);
        assertEquals(1, indeterminate.attempts.get(),
                "a fenced session must not process a retried shutdown request");
    }

    @Test
    void queuedBusWorkIsDiscardedAfterEarlierProtocolFailure() throws Exception {
        final List<String> events = new CopyOnWriteArrayList<>();
        server.addLocalListener(events::add);
        final FakeShutdownSession failure = new FakeShutdownSession(
                RemoteSession.FlowWriteResult.COMMITTED, false);
        failure.failProtocol = true;
        final RemoteFrame malformed = new RemoteFrame('C', RemoteChannel.BUS, "failure-session", 1L,
                RemoteOpcodes.BUS_MESSAGE, RemoteProtocol.payloadUtf8("<Message>"));
        final RemoteFrame valid = new RemoteFrame('C', RemoteChannel.BUS, "failure-session", 2L,
                RemoteOpcodes.BUS_MESSAGE, RemoteProtocol.payloadUtf8(VALID_MESSAGE_XML));
        server.processFrame(failure, malformed);
        server.processFrame(failure, valid);
        awaitCondition(() -> failure.protocolFailures.get() == 1, 3_000L);
        Thread.sleep(250L);
        assertTrue(events.isEmpty(), "queued frames after a protocol failure must be discarded");
    }

    @Test
    void shutdownIsProcessedAfterEarlierQueuedMessagesFromSameSession() throws Exception {
        final List<String> events = new CopyOnWriteArrayList<>();
        server.addLocalListener(message -> events.add("message"));
        server.setShutdownHandler(() -> events.add("shutdown"));
        final FakeShutdownSession session = new FakeShutdownSession(
                RemoteSession.FlowWriteResult.COMMITTED, false);
        final RemoteFrame valid = new RemoteFrame('C', RemoteChannel.BUS, "shutdown-session", 1L,
                RemoteOpcodes.BUS_MESSAGE, RemoteProtocol.payloadUtf8(VALID_MESSAGE_XML));
        server.processFrame(session, valid);
        server.processFrame(session, shutdownFrame());
        awaitCondition(() -> events.contains("shutdown"), 5_000L);
        assertEquals(List.of("message", "shutdown"), events,
                "shutdown side effects must run after previously queued messages");
    }

    @Test
    void remoteListenerHandoffIsBoundedAndReportsOverload() throws Exception {
        final MessageBus bus = MessageBus.getInstance("bounded-handoff-test");
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final MessageListener blocking = message -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        bus.registerListener(blocking, MessageChannel.TAG);
        try {
            final Message message = new Message(MessageChannel.TAG, ChannelEvent.TAG_ADD,
                    "00000000-0000-0000-0000-000000000001");
            assertTrue(bus.fireRemoteEvent(message));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            int accepted = 0;
            while (bus.fireRemoteEvent(message)) {
                accepted++;
                if (accepted > 1000) {
                    break;
                }
            }
            assertEquals(256, accepted,
                    "network-origin listener handoff must be bounded and report overload");
        } finally {
            release.countDown();
            bus.unregisterListener(blocking, MessageChannel.TAG);
        }
    }

    @Test
    void localEventsStayFifoAndOffProducerThreadWhileRemoteHandoffIsSaturated() throws Exception {
        final MessageBus bus = MessageBus.getInstance("fifo-saturation-test");
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger processed = new AtomicInteger();
        final List<String> tracked = new CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicReference<Thread> localRunner =
                new java.util.concurrent.atomic.AtomicReference<>();
        final Thread producer = Thread.currentThread();
        final MessageListener listener = message -> {
            final String source = message.getSource();
            if (source.endsWith("-block")) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (source.contains("-local")) {
                localRunner.set(Thread.currentThread());
            }
            if (source.endsWith("-tracked")) {
                tracked.add(source);
            }
            processed.incrementAndGet();
        };
        bus.registerListener(listener, MessageChannel.TAG);
        try {
            final Message blocking = new Message(MessageChannel.TAG, ChannelEvent.TAG_ADD,
                    "00000000-0000-0000-0000-0000000000b1-block");
            final Message first = new Message(MessageChannel.TAG, ChannelEvent.TAG_ADD,
                    "00000000-0000-0000-0000-000000000001-tracked");
            final Message second = new Message(MessageChannel.TAG, ChannelEvent.TAG_ADD,
                    "00000000-0000-0000-0000-000000000002-tracked");
            final Message filler = new Message(MessageChannel.TAG, ChannelEvent.TAG_ADD,
                    "00000000-0000-0000-0000-0000000000f0");
            final Message local = new Message(MessageChannel.TAG, ChannelEvent.TAG_ADD,
                    "00000000-0000-0000-0000-000000000003-local-tracked");

            assertTrue(bus.fireRemoteEvent(blocking));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(bus.fireRemoteEvent(first));
            assertTrue(bus.fireRemoteEvent(second));
            int acceptedFillers = 0;
            while (acceptedFillers < 254 && bus.fireRemoteEvent(filler)) {
                acceptedFillers++;
            }
            assertEquals(254, acceptedFillers,
                    "remote handoff must admit the remaining bounded slots");
            assertFalse(bus.fireRemoteEvent(filler),
                    "further remote events must be rejected once the remote handoff is saturated");

            final java.util.concurrent.Future<Void> localFuture = bus.fireEvent(local);
            assertFalse(localFuture.isDone(),
                    "a local event must not execute inline on the producer thread while the dispatcher is busy");
            assertTrue(localRunner.get() == null,
                    "the local listener must not run before previously queued events");
            assertTrue(tracked.isEmpty(),
                    "no queued event may overtake the blocked head event");

            release.countDown();
            localFuture.get(10, TimeUnit.SECONDS);
            awaitCondition(() -> processed.get() == 258, 10_000L);
            assertEquals(List.of(
                            "00000000-0000-0000-0000-000000000001-tracked",
                            "00000000-0000-0000-0000-000000000002-tracked",
                            "00000000-0000-0000-0000-000000000003-local-tracked"),
                    tracked,
                    "single FIFO dispatcher must preserve remote-before-local ordering");
            assertTrue(localRunner.get() != null && localRunner.get() != producer,
                    "local event listeners must never run on the producer thread");
        } finally {
            release.countDown();
            bus.unregisterListener(listener, MessageChannel.TAG);
        }
    }

    @Test
    void lateBusFailureAfterSessionCloseDoesNotReinsertTerminatedState() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        server.addLocalListener(message -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("late listener failure");
        });
        final FakeShutdownSession session = new FakeShutdownSession(
                RemoteSession.FlowWriteResult.COMMITTED, false);
        final RemoteFrame valid = new RemoteFrame('C', RemoteChannel.BUS, "late-failure-session", 1L,
                RemoteOpcodes.BUS_MESSAGE, RemoteProtocol.payloadUtf8(VALID_MESSAGE_XML));
        try {
            server.processFrame(session, valid);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            server.sessionClosed(session);
            assertEquals(0, server.trackedSessionStates(),
                    "closing a session must remove its tracked state immediately");
            release.countDown();
            awaitCondition(() -> session.protocolFailures.get() == 1, 5_000L);
            assertEquals(0, server.trackedSessionStates(),
                    "a late failure must not leave a permanent marker for a disconnected session");
        } finally {
            release.countDown();
        }
    }

    private static void awaitCondition(final BooleanSupplier condition, final long timeoutMillis)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean());
    }

    private static final String VALID_MESSAGE_XML = "<Message><channel>TRANSACTION</channel>"
            + "<event>TRANSACTION_ADD</event><source>00000000-0000-0000-0000-000000000001</source><properties>"
            + "<property key=\"TRANSACTION\" type=\"Transaction\" "
            + "uuid=\"00000000-0000-0000-0000-000000000002\"/>"
            + "<property key=\"ACCOUNT\" type=\"Account\" "
            + "uuid=\"00000000-0000-0000-0000-000000000003\"/></properties></Message>";

    private static final class FakeShutdownSession implements RemoteSession {
        private final RemoteSession.FlowWriteResult writeResult;
        private final boolean delay;
        private final CountDownLatch attempted = new CountDownLatch(1);
        private final CountDownLatch releaseWrite = new CountDownLatch(1);
        private final CountDownLatch closed = new CountDownLatch(1);
        private final AtomicLong timeoutMillis = new AtomicLong(-1L);
        private final AtomicInteger attempts = new AtomicInteger();
        private final AtomicInteger protocolFailures = new AtomicInteger();
        private volatile boolean open = true;
        private volatile boolean failProtocol;

        private FakeShutdownSession(final boolean acknowledged, final boolean delay) {
            this(acknowledged ? RemoteSession.FlowWriteResult.COMMITTED
                    : RemoteSession.FlowWriteResult.ABORTED, delay);
        }

        private FakeShutdownSession(final RemoteSession.FlowWriteResult writeResult, final boolean delay) {
            this.writeResult = writeResult;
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
            return open;
        }

        @Override
        public void send(final String opcode, final byte[] payload) throws RemoteSecurityException {
            attempted.countDown();
            if (writeResult != RemoteSession.FlowWriteResult.COMMITTED) {
                throw new RemoteSecurityException("Outbound remote frame queue is full");
            }
        }

        @Override
        public RemoteSession.FlowWriteResult sendFlowControlled(final String opcode, final byte[] payload,
                                                               final long timeoutMillis,
                                                               final BooleanSupplier cancelled)
                throws RemoteSecurityException, InterruptedException {
            attempts.incrementAndGet();
            this.timeoutMillis.set(timeoutMillis);
            attempted.countDown();
            if (delay && !releaseWrite.await(5, TimeUnit.SECONDS)) {
                return RemoteSession.FlowWriteResult.INDETERMINATE;
            }
            return writeResult;
        }

        @Override
        public void requireCapability(final RemoteCapability capability) throws RemoteSecurityException {
            if (!getCapabilities().contains(capability)) {
                throw new RemoteSecurityException("Missing capability");
            }
        }

        @Override
        public void failProtocol(final String reason) {
            protocolFailures.incrementAndGet();
            if (failProtocol) {
                open = false;
            }
        }

        @Override
        public void close() {
            open = false;
            closed.countDown();
        }
    }
}
