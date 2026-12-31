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

import jgnash.engine.DataStoreType;
import jgnash.engine.message.MessageBusServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteProtocolEnforcementIntegrationTest {

    private static RemoteSecurityTestSupport support;
    private static final RemoteLimits LIMITS = RemoteLimits.builder()
            .failedAuthBackoffBaseMillis(1)
            .failedAuthBackoffMaxMillis(1)
            .failedAuthBlockDurationMillis(1)
            .build();

    @TempDir
    static Path tempDir;

    private MessageBusServer server;
    private int port;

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
        assertTrue(server.startServer(DataStoreType.H2_DATABASE, "/not/used"));
    }

    @AfterEach
    void tearDown() {
        server.stopServer();
    }

    private final class RawSession implements AutoCloseable {
        private final RemoteSecurityTestSupport.RawTlsClient raw;
        private final String sessionId;
        private long sequence;

        private RawSession() throws Exception {
            Thread.sleep(10L);
            final javax.net.ssl.SSLContext context = support.sslContext(support.busOnlyClient,
                    support.clientTrustStore, "TLSv1.3");
            raw = new RemoteSecurityTestSupport.RawTlsClient("localhost", port, context);
            raw.send(RemoteProtocol.encodeHello(RemoteChannel.BUS, RemoteProtocol.newToken()));
            final String welcome = raw.readLine();
            assertNotNull(welcome);
            sessionId = RemoteProtocol.parseWelcome(welcome).sessionId();
            final RemoteFrame database = readFrame();
            assertEquals(RemoteOpcodes.BUS_DATABASE, database.opcode());
            final RemoteFrame dataStoreType = readFrame();
            assertEquals(RemoteOpcodes.BUS_TYPE, dataStoreType.opcode());
        }

        private String encode(final char direction, final String frameSessionId, final long seq,
                              final String opcode, final byte[] payload) throws Exception {
            return RemoteProtocol.encodeFrame(new RemoteFrame(direction, RemoteChannel.BUS, frameSessionId,
                    seq, opcode, payload), LIMITS.maxMessageBytes());
        }

        private String encode(final String opcode, final String payload) throws Exception {
            sequence++;
            return encode('C', sessionId, sequence, opcode, RemoteProtocol.payloadUtf8(payload));
        }

        private RemoteFrame readFrame() throws Exception {
            final String line = raw.readLine();
            assertNotNull(line, "expected a server frame");
            return RemoteProtocol.decodeFrame(line, LIMITS.maxFrameBytes(), LIMITS.maxMessageBytes());
        }

        private void sendFrame(final String line) throws Exception {
            raw.send(line);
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
    void openIdleConnectionIsNotMistakenForClosed() throws Exception {
        try (RawSession session = new RawSession()) {
            assertFalse(session.raw.isClosedByPeer(), "idle open connection must not report closed");
        }
    }

    @Test
    void unsupportedProtocolVersionsAreRejected() throws Exception {
        for (final String version : new String[]{"0", "2"}) {
            try (RemoteSecurityTestSupport.RawTlsClient raw = new RemoteSecurityTestSupport.RawTlsClient(
                    "localhost", port, support.sslContext(support.busOnlyClient, support.clientTrustStore,
                    "TLSv1.3"))) {
                raw.send("JGNASH-REMOTE/" + version + " HELLO BUS " + RemoteProtocol.newToken());
                assertTrue(raw.isClosedByPeer());
            }
        }
    }

    @Test
    void replayWrongDirectionWrongSessionWrongChannelAndServerOnlyOpcodesAreRejected() throws Exception {
        final String validMessage = "<Message><channel>TRANSACTION</channel>"
                + "<event>TRANSACTION_ADD</event><source>00000000-0000-0000-0000-000000000001</source>"
                + "<properties><property key=\"TRANSACTION\" type=\"Transaction\" "
                + "uuid=\"00000000-0000-0000-0000-000000000002\"/>"
                + "<property key=\"ACCOUNT\" type=\"Account\" "
                + "uuid=\"00000000-0000-0000-0000-000000000003\"/></properties></Message>";
        try (RawSession session = new RawSession()) {
            final String valid = session.encode(RemoteOpcodes.BUS_MESSAGE, validMessage);
            session.sendFrame(valid);
            final RemoteFrame broadcast = session.readFrame();
            assertEquals(RemoteOpcodes.BUS_MESSAGE, broadcast.opcode());
            assertEquals(session.sessionId + " " + validMessage,
                    RemoteProtocol.decodeUtf8(broadcast.payload(), LIMITS.maxMessageBytes()));
            // Replaying the exact frame/sequence must terminate the session
            session.sendFrame(valid);
            session.assertClosed();
        }

        try (RawSession session = new RawSession()) {
            session.sendFrame(session.encode('S', session.sessionId, 1, RemoteOpcodes.BUS_MESSAGE,
                    RemoteProtocol.payloadUtf8(validMessage)));
            session.assertClosed();
        }

        try (RawSession session = new RawSession()) {
            session.sendFrame(session.encode('C', RemoteProtocol.newToken(), 1, RemoteOpcodes.BUS_MESSAGE,
                    RemoteProtocol.payloadUtf8(validMessage)));
            session.assertClosed();
        }

        try (RawSession session = new RawSession()) {
            session.sendFrame(RemoteProtocol.encodeFrame(new RemoteFrame('C', RemoteChannel.LOCK,
                    session.sessionId, 1, RemoteOpcodes.BUS_MESSAGE, RemoteProtocol.payloadUtf8(validMessage)),
                    LIMITS.maxMessageBytes()));
            session.assertClosed();
        }

        try (RawSession session = new RawSession()) {
            // Clients must not inject server-only metadata opcodes
            session.sendFrame(session.encode('C', session.sessionId, 1, RemoteOpcodes.BUS_DATABASE,
                    RemoteProtocol.payloadUtf8("/etc/passwd")));
            session.assertClosed();
        }
    }

    @Test
    void truncatedMalformedOversizedAndInvalidXmlFramesAreRejected() throws Exception {
        try (RawSession session = new RawSession()) {
            session.sendFrame("JGNASH-FRAME/1 C BUS " + session.sessionId + " 1 BUS_MESSAGE");
            session.assertClosed();
        }

        try (RawSession session = new RawSession()) {
            session.sendFrame("JGNASH-FRAME/1 C BUS " + session.sessionId + " 1 BUS_MESSAGE !!!not-base64!!!");
            session.assertClosed();
        }

        try (RawSession session = new RawSession()) {
            final byte[] oversized = new byte[LIMITS.maxMessageBytes() + 1];
            java.util.Arrays.fill(oversized, (byte) 'a');
            session.sendFrame(session.encode('C', session.sessionId, 1, RemoteOpcodes.BUS_MESSAGE, oversized));
            session.assertClosed();
        }

        try (RawSession session = new RawSession()) {
            session.sendFrame(session.encode(RemoteOpcodes.BUS_MESSAGE,
                    "<!DOCTYPE Message [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><Message>&x;</Message>"));
            session.assertClosed();
        }

        try (RawSession session = new RawSession()) {
            session.sendFrame(session.encode(RemoteOpcodes.BUS_MESSAGE, "<PATH>/etc/passwd</PATH>"));
            session.assertClosed();
        }

        // Attempting protocol bytes before TLS completes is never served
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 2000);
            socket.setSoTimeout(1500);
            socket.getOutputStream().write(("JGNASH-FRAME/1 C BUS " + "0".repeat(32)
                    + " 1 BUS_MESSAGE " + "PG1lc3NhZ2UvPg==" + "\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            final int value = socket.getInputStream().read();
            assertTrue(value < 0);
        } catch (final java.io.IOException expected) {
            // reset/closed is acceptable
        }
    }
}
