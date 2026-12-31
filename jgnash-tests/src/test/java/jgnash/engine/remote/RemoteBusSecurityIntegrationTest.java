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
package jgnash.engine.remote;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jgnash.engine.DataStoreType;
import jgnash.engine.message.MessageBus;
import jgnash.engine.message.MessageBusServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteBusSecurityIntegrationTest {

    private static final String SOURCE = "00000000-0000-0000-0000-000000000001";
    private static final String VALID_MESSAGE_XML = "<Message><channel>TRANSACTION</channel>"
            + "<event>TRANSACTION_ADD</event><source>" + SOURCE + "</source><properties>"
            + "<property key=\"TRANSACTION\" type=\"Transaction\" "
            + "uuid=\"00000000-0000-0000-0000-000000000002\"/>"
            + "<property key=\"ACCOUNT\" type=\"Account\" "
            + "uuid=\"00000000-0000-0000-0000-000000000003\"/></properties></Message>";

    private static RemoteSecurityTestSupport support;
    private static final RemoteLimits LIMITS = RemoteLimits.defaults();

    @TempDir
    static Path tempDir;

    private MessageBusServer server;
    private int port;
    private final CountDownLatch shutdownInvoked = new CountDownLatch(1);
    private final BlockingQueue<String> localEvents = new LinkedBlockingQueue<>();

    @BeforeAll
    static void beforeAll() throws Exception {
        support = RemoteSecurityTestSupport.create(tempDir.resolve("security"));
    }

    @BeforeEach
    void setUp() throws Exception {
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(LIMITS, support.busPolicy()));
        port = RemoteSecurityTestSupport.freePort();
        server = new MessageBusServer(port, serverSecurity);
        server.setShutdownHandler(shutdownInvoked::countDown);
        server.addLocalListener(localEvents::add);
        assertTrue(server.startServer(DataStoreType.H2_DATABASE, "/not/used"));
    }

    @AfterEach
    void tearDown() {
        server.stopServer();
    }

    private final class Client implements AutoCloseable {
        private final RemoteClientConnection connection;
        private final BlockingQueue<RemoteFrame> frames = new LinkedBlockingQueue<>();
        private final AtomicReference<String> sessionId = new AtomicReference<>();
        private final CountDownLatch closed = new CountDownLatch(1);

        private Client(final RemoteSecurityTestSupport.Identity identity) throws Exception {
            final RemoteSecurityContext context =
                    RemoteSecurityContext.client(support.clientConfig(identity, LIMITS));
            connection = new RemoteClientConnection(context, "localhost", port, RemoteChannel.BUS,
                    new RemoteClientDelegate() {
                        @Override
                        public void onConnected(final RemoteSession session) {
                            sessionId.set(session.getSessionId());
                        }

                        @Override
                        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
                            frames.add(frame);
                        }

                        @Override
                        public void onClosed(final RemoteSession session) {
                            closed.countDown();
                        }
                    });
        }

        private boolean connect() {
            return connection.connect();
        }

        private void send(final String opcode, final String payload) throws Exception {
            connection.send(opcode, RemoteProtocol.payloadUtf8(payload));
        }

        private RemoteFrame await(final String opcode) throws Exception {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                final RemoteFrame frame = frames.poll(100, TimeUnit.MILLISECONDS);
                if (frame != null && opcode.equals(frame.opcode())) {
                    return frame;
                }
            }
            throw new AssertionError("Timed out waiting for opcode: " + opcode);
        }

        @Override
        public void close() {
            connection.close();
        }
    }

    @Test
    void messagesAreValidatedAndBroadcastWithServerAuthenticatedOrigin() throws Exception {
        try (Client first = new Client(support.busOnlyClient);
             Client second = new Client(support.busOnlyClient)) {
            assertTrue(first.connect());
            assertTrue(second.connect());
            await().atMost(5, TimeUnit.SECONDS).until(() -> first.sessionId.get() != null);
            await().atMost(5, TimeUnit.SECONDS).until(() -> second.sessionId.get() != null);
            assertNotNull(first.sessionId.get());
            assertNotNull(second.sessionId.get());

            final String spoofedXml = "<Message><channel>TRANSACTION</channel><event>TRANSACTION_ADD</event>"
                    + "<source>11111111-1111-1111-1111-111111111111</source><properties>"
                    + "<property key=\"TRANSACTION\" type=\"Transaction\" "
                    + "uuid=\"00000000-0000-0000-0000-000000000002\"/>"
                    + "<property key=\"ACCOUNT\" type=\"Account\" "
                    + "uuid=\"00000000-0000-0000-0000-000000000003\"/></properties></Message>";
            first.send(RemoteOpcodes.BUS_MESSAGE, spoofedXml);

            final RemoteFrame firstFrame = first.await(RemoteOpcodes.BUS_MESSAGE);
            final RemoteFrame secondFrame = second.await(RemoteOpcodes.BUS_MESSAGE);
            final String firstPayload = RemoteProtocol.decodeUtf8(firstFrame.payload(), LIMITS.maxMessageBytes());
            final String secondPayload = RemoteProtocol.decodeUtf8(secondFrame.payload(), LIMITS.maxMessageBytes());
            assertEquals(first.sessionId.get() + " " + spoofedXml, firstPayload);
            assertEquals(firstPayload, secondPayload);
            assertTrue(firstPayload.startsWith(first.sessionId.get() + " "));

            assertEquals(spoofedXml, localEvents.poll(3, TimeUnit.SECONDS));

            final String secondXml = "<Message><channel>ACCOUNT</channel><event>ACCOUNT_MODIFY</event>"
                    + "<source>22222222-2222-2222-2222-222222222222</source><properties>"
                    + "<property key=\"ACCOUNT\" type=\"Account\" "
                    + "uuid=\"00000000-0000-0000-0000-000000000004\"/></properties></Message>";
            second.send(RemoteOpcodes.BUS_MESSAGE, secondXml);
            final RemoteFrame fromSecond = first.await(RemoteOpcodes.BUS_MESSAGE);
            assertEquals(second.sessionId.get() + " " + secondXml,
                    RemoteProtocol.decodeUtf8(fromSecond.payload(), LIMITS.maxMessageBytes()));

            // Client cannot inject server-only metadata opcodes
            first.connection.send(RemoteOpcodes.BUS_DATABASE, "/etc/passwd".getBytes(StandardCharsets.UTF_8));
            assertTrue(first.closed.await(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void shutdownRequiresExplicitCapabilityAndNotifiesOtherClients() throws Exception {
        try (Client bystander = new Client(support.busOnlyClient);
             Client denied = new Client(support.busOnlyClient);
             Client authorized = new Client(support.shutdownClient)) {
            assertTrue(bystander.connect());
            assertTrue(denied.connect());
            assertTrue(authorized.connect());

            denied.send(RemoteOpcodes.BUS_SHUTDOWN, "");
            final RemoteFrame deniedAck = denied.await(RemoteOpcodes.BUS_SHUTDOWN_ACK);
            assertEquals("DENIED", RemoteProtocol.decodeUtf8(deniedAck.payload(), LIMITS.maxMessageBytes()));
            assertEquals(1L, shutdownInvoked.getCount());
            assertTrue(denied.connection.isConnected());

            // A bus-only client is still usable after a denied shutdown attempt
            bystander.send(RemoteOpcodes.BUS_MESSAGE, VALID_MESSAGE_XML);
            assertEquals(VALID_MESSAGE_XML, localEvents.poll(3, TimeUnit.SECONDS));

            authorized.send(RemoteOpcodes.BUS_SHUTDOWN, "");
            final RemoteFrame okAck = authorized.await(RemoteOpcodes.BUS_SHUTDOWN_ACK);
            assertEquals("OK", RemoteProtocol.decodeUtf8(okAck.payload(), LIMITS.maxMessageBytes()));
            final RemoteFrame shuttingDown = bystander.await(RemoteOpcodes.BUS_SHUTTING_DOWN);
            assertEquals(0, shuttingDown.payload().length);
            assertTrue(shutdownInvoked.await(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void messageBusClientFacadeReadsMetadataAndRequestsAuthenticatedShutdown() throws Exception {
        final MessageBus bus = MessageBus.getInstance("sec04-bus-facade");
        final RemoteSecurityContext busClient =
                RemoteSecurityContext.client(support.clientConfig(support.busOnlyClient, LIMITS));
        final RemoteSecurityContext shutdownClient =
                RemoteSecurityContext.client(support.clientConfig(support.shutdownClient, LIMITS));
        try {
            assertTrue(bus.setRemote("localhost", port, busClient));
            assertEquals("/not/used", bus.getRemoteDataBasePath());
            assertEquals(DataStoreType.H2_DATABASE, bus.getRemoteDataStoreType());

            assertFalse(bus.shutDownRemoteServer("localhost", port, busClient));
            assertEquals(1L, shutdownInvoked.getCount());

            assertTrue(bus.shutDownRemoteServer("localhost", port, shutdownClient));
            assertTrue(shutdownInvoked.await(3, TimeUnit.SECONDS));
        } finally {
            bus.setLocal();
        }
    }

    @Test
    void localOnlySystemEventsAndDisallowedPropertiesAreRejected() throws Exception {
        try (Client system = new Client(support.busOnlyClient)) {
            assertTrue(system.connect());
            system.send(RemoteOpcodes.BUS_MESSAGE,
                    "<Message><channel>SYSTEM</channel><event>FILE_CLOSING</event><source>"
                            + SOURCE + "</source><properties></properties></Message>");
            assertTrue(system.closed.await(3, TimeUnit.SECONDS),
                    "a SYSTEM lifecycle event must not be accepted over the message bus");
        }
        assertTrue(localEvents.isEmpty(), "rejected lifecycle events must not reach local listeners");
        // Let the per-IP failed-authentication backoff after the protocol rejection elapse.
        Thread.sleep(500L);

        try (Client badProperty = new Client(support.busOnlyClient)) {
            assertTrue(badProperty.connect());
            badProperty.send(RemoteOpcodes.BUS_MESSAGE,
                    "<Message><channel>ACCOUNT</channel><event>ACCOUNT_ADD</event><source>"
                            + SOURCE + "</source><properties><property key=\"CONFIG\" type=\"Config\" "
                            + "uuid=\"00000000-0000-0000-0000-000000000005\"/></properties></Message>");
            assertTrue(badProperty.closed.await(3, TimeUnit.SECONDS),
                    "a disallowed channel/event/property combination must be rejected");
        }
        assertTrue(localEvents.isEmpty());
    }

    @Test
    void channelHandshakeRequiresBusCapability() throws Exception {
        try (Client dataOnly = new Client(support.dataOnlyClient)) {
            assertFalse(dataOnly.connect());
        }
    }
}
