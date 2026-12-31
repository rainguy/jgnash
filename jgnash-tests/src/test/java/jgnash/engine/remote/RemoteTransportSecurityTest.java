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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import jgnash.engine.DataStoreType;
import jgnash.engine.message.MessageBusServer;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteTransportSecurityTest {

    private static RemoteSecurityTestSupport support;

    private static final RemoteLimits LIMITS = RemoteLimits.builder()
            .failedAuthBackoffBaseMillis(1)
            .failedAuthBackoffMaxMillis(1)
            .failedAuthBlockDurationMillis(1)
            .build();

    @TempDir
    static Path tempDir;

    private static final RemoteClientDelegate NOOP_DELEGATE = new RemoteClientDelegate() {
        @Override
        public void onConnected(final RemoteSession session) {
        }

        @Override
        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
        }

        @Override
        public void onClosed(final RemoteSession session) {
        }
    };

    @BeforeAll
    static void beforeAll() throws Exception {
        support = RemoteSecurityTestSupport.create(tempDir.resolve("security"));
    }

    private static MessageBusServer startServer(final RemoteSecurityContext security) throws IOException {
        final int port = RemoteSecurityTestSupport.freePort();
        final MessageBusServer server = new MessageBusServer(port, security);
        assertTrue(server.startServer(DataStoreType.H2_DATABASE, "/not/used"));
        return server;
    }

    private static boolean connect(final RemoteSecurityContext client, final int port) {
        final RemoteClientConnection connection = new RemoteClientConnection(client, "localhost", port,
                RemoteChannel.BUS, NOOP_DELEGATE);
        try {
            return connection.connect();
        } finally {
            connection.close();
        }
    }

    @Test
    void validTls13MutualAuthConnectionSucceedsAndPlaintextIsRejected() throws Exception {
        final RemoteLimits limits = LIMITS;
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(limits, support.busPolicy()));
        final int port = RemoteSecurityTestSupport.freePort();
        final MessageBusServer server = new MessageBusServer(port, serverSecurity);
        assertTrue(server.startServer(DataStoreType.H2_DATABASE, "/not/used"));
        try {
            final RemoteSecurityContext client =
                    RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));
            assertTrue(connect(client, port));

            // Plaintext remote protocol or legacy control text must never be served on the TLS port
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 2000);
                socket.setSoTimeout(2000);
                final OutputStream output = socket.getOutputStream();
                final InputStream input = socket.getInputStream();
                output.write(("JGNASH-REMOTE/1 HELLO BUS " + RemoteProtocol.newToken() + "\n")
                        .getBytes(StandardCharsets.UTF_8));
                output.write("<STOP_SERVER>\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
                try {
                    final int value = input.read();
                    assertTrue(value < 0, "TLS port must not answer plaintext protocol bytes");
                } catch (final IOException expected) {
                    // connection reset/closed is expected
                }
            }
        } finally {
            server.stopServer();
        }
    }

    @Test
    void tls12ClientIsRejectedByTls13OnlyServer() throws Exception {
        final RemoteLimits limits = LIMITS;
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(limits, support.busPolicy()));
        final int port = RemoteSecurityTestSupport.freePort();
        final MessageBusServer server = new MessageBusServer(port, serverSecurity);
        assertTrue(server.startServer(DataStoreType.H2_DATABASE, "/not/used"));
        try {
            final javax.net.ssl.SSLContext tls12 = support.sslContext(support.fullClient,
                    support.clientTrustStore, "TLSv1.2");
            assertThrows(Exception.class, () -> new RemoteSecurityTestSupport.RawTlsClient(
                    "localhost", port, tls12, "TLSv1.2"));
        } finally {
            server.stopServer();
        }
    }

    @Test
    void missingUnauthorizedWrongEkuExpiredAndUntrustedClientCertificatesAreRejected() throws Exception {
        final RemoteLimits limits = LIMITS;
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int port = RemoteSecurityTestSupport.freePort();
        final MessageBusServer server = new MessageBusServer(port, serverSecurity);
        assertTrue(server.startServer(DataStoreType.H2_DATABASE, "/not/used"));
        try {
            final RemoteSecurityContext validClient =
                    RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));
            assertTrue(connect(validClient, port));

            final RemoteSecurityContext missingIdentity = RemoteSecurityContext.client(
                    support.clientConfigWithoutIdentity(limits));
            assertFalse(connect(missingIdentity, port));
            Thread.sleep(10L);
            assertTrue(connect(validClient, port));

            assertFalse(connect(RemoteSecurityContext.client(
                    support.clientConfig(support.unauthorizedClient, limits)), port));
            Thread.sleep(10L);
            assertTrue(connect(validClient, port));

            assertFalse(connect(RemoteSecurityContext.client(
                    support.clientConfig(support.wrongEkuClient, limits)), port));
            Thread.sleep(10L);
            assertTrue(connect(validClient, port));

            assertFalse(connect(RemoteSecurityContext.client(
                    support.clientConfig(support.expiredClient, limits)), port));
            Thread.sleep(10L);
            assertTrue(connect(validClient, port));

            assertFalse(connect(RemoteSecurityContext.client(
                    support.clientConfig(support.untrustedClient, limits)), port));
        } finally {
            server.stopServer();
        }
    }

    @Test
    void wrongHostUntrustedAndExpiredServerCertificatesAreRejectedByClient() throws Exception {
        final RemoteLimits limits = LIMITS;
        final Path policy = support.busPolicy();
        final RemoteSecurityContext client =
                RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));

        final java.util.List<RemoteSecurityTestSupport.Identity> badServers = java.util.List.of(
                support.wrongHostServer, support.untrustedServer, support.expiredServer);
        for (final RemoteSecurityTestSupport.Identity identity : badServers) {
            final RemoteSecurityContext serverSecurity = RemoteSecurityContext.server(
                    support.serverConfig(limits, policy, identity));
            final int port = RemoteSecurityTestSupport.freePort();
            final MessageBusServer server = new MessageBusServer(port, serverSecurity);
            assertTrue(server.startServer(DataStoreType.H2_DATABASE, "/not/used"));
            try {
                assertFalse(connect(client, port), "server identity should be rejected: " + identity.name());
            } finally {
                server.stopServer();
            }
        }
    }

    @Test
    void clientUsesExplicitTrustStoreAndTls13Protocol() throws Exception {
        final RemoteLimits limits = LIMITS;
        final RemoteSecurityContext serverSecurity =
                RemoteSecurityContext.server(support.serverConfig(limits, support.busPolicy()));
        final int port = RemoteSecurityTestSupport.freePort();
        final MessageBusServer server = new MessageBusServer(port, serverSecurity);
        assertTrue(server.startServer(DataStoreType.H2_DATABASE, "/not/used"));
        try {
            final javax.net.ssl.SSLContext context = support.sslContext(support.fullClient,
                    support.clientTrustStore, "TLSv1.3");
            try (RemoteSecurityTestSupport.RawTlsClient raw =
                         new RemoteSecurityTestSupport.RawTlsClient("localhost", port, context)) {
                raw.send("JGNASH-REMOTE/1 HELLO BUS " + RemoteProtocol.newToken());
                final String welcome = raw.readLine();
                assertNotNull(welcome);
                assertTrue(welcome.startsWith(RemoteProtocol.WELCOME_PREFIX));
                final RemoteProtocol.Welcome parsed = RemoteProtocol.parseWelcome(welcome);
                assertNotNull(parsed.sessionId());
                assertEquals(RemoteProtocol.TOKEN_HEX_LENGTH, parsed.sessionId().length());
                assertEquals("TLSv1.3", rawSocketProtocol(raw));
            }
        } finally {
            server.stopServer();
        }
    }

    private static String rawSocketProtocol(final RemoteSecurityTestSupport.RawTlsClient raw) throws Exception {
        final java.lang.reflect.Field field = raw.getClass().getDeclaredField("socket");
        field.setAccessible(true);
        final javax.net.ssl.SSLSocket socket = (javax.net.ssl.SSLSocket) field.get(raw);
        return socket.getSession().getProtocol();
    }
}
