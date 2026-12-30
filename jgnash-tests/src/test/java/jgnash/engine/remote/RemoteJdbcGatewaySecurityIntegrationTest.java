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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import jgnash.engine.DataStoreType;
import jgnash.engine.Engine;
import jgnash.engine.EngineFactory;
import jgnash.engine.jpa.JpaH2DataStore;
import jgnash.engine.jpa.JpaNetworkServer;
import jgnash.engine.jpa.SqlUtils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteJdbcGatewaySecurityIntegrationTest {

    private static RemoteSecurityTestSupport support;

    @TempDir
    static Path tempDir;

    private ServerHandle serverHandle;

    @BeforeAll
    static void beforeAll() throws Exception {
        support = RemoteSecurityTestSupport.create(tempDir.resolve("security"));
    }

    @AfterEach
    void tearDown() throws Exception {
        EngineFactory.closeEngine(EngineFactory.DEFAULT);
        if (serverHandle != null) {
            serverHandle.close();
            serverHandle = null;
        }
    }

    private static int freePortBlock() throws IOException {
        final int offset = ThreadLocalRandom.current().nextInt(10000);
        for (int attempt = 0; attempt < 2000; attempt++) {
            final int base = 20000 + ((offset + attempt * 4) % 40000);
            final ServerSocket[] sockets = new ServerSocket[4];
            try {
                for (int i = 0; i < sockets.length; i++) {
                    sockets[i] = new ServerSocket();
                    sockets[i].bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), base + i));
                }
                return base;
            } catch (final IOException ignored) {
                // try the next block
            } finally {
                for (final ServerSocket socket : sockets) {
                    if (socket != null) {
                        try {
                            socket.close();
                        } catch (final IOException ignored) {
                            // ignore
                        }
                    }
                }
            }
        }
        throw new IOException("Unable to allocate a contiguous free port block");
    }

    private String createH2Database(final String name, final char[] password) throws Exception {
        final Path file = tempDir.resolve(name + JpaH2DataStore.H2_FILE_EXT);
        EngineFactory.bootLocalEngine(file.toString(), EngineFactory.DEFAULT, EngineFactory.EMPTY_PASSWORD,
                DataStoreType.H2_DATABASE);
        EngineFactory.getEngine(EngineFactory.DEFAULT).setCreateBackups(false);
        EngineFactory.closeEngine(EngineFactory.DEFAULT);
        SqlUtils.changePassword(file.toString(), EngineFactory.EMPTY_PASSWORD, password);
        return file.toString();
    }

    private static RemoteLimits bootLimits() {
        return RemoteLimits.builder()
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .maxDatabaseAttemptBurst(32)
                .databaseAttemptRefillMillis(1000)
                .maxDatabaseAttemptsInProgress(16)
                .databaseAttemptBackoffBaseMillis(50)
                .databaseAttemptBackoffMaxMillis(50)
                .maxLockWaitSeconds(5)
                .build();
    }

    private static RemoteLimits throttleLimits() {
        return RemoteLimits.builder()
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .maxDatabaseAttemptBurst(2)
                .databaseAttemptRefillMillis(3000)
                .maxDatabaseAttemptsInProgress(8)
                .databaseAttemptBackoffBaseMillis(300)
                .databaseAttemptBackoffMaxMillis(300)
                .maxLockWaitSeconds(5)
                .build();
    }

    private ServerHandle startServer(final String databaseFile, final char[] password,
                                     final RemoteLimits limits) throws Exception {
        final RemoteSecurityConfig serverConfig = support.serverConfig(limits, support.defaultPolicy());
        final int port = freePortBlock();
        serverHandle = new ServerHandle(databaseFile, port, password, serverConfig);
        serverHandle.start();
        return serverHandle;
    }

    private static Connection connectThroughTunnel(final int tunnelPort, final char[] password)
            throws SQLException {
        final Properties properties = new Properties();
        properties.setProperty("user", "JGNASH");
        properties.setProperty("password", new String(password));
        DriverManager.setLoginTimeout(5);
        return DriverManager.getConnection("jdbc:h2:tcp://127.0.0.1:" + tunnelPort + "/jgnash", properties);
    }

    @Test
    void wrongDatabasePasswordCannotBootRemoteClientAndPasswordIsNeverLogged() throws Exception {
        final char[] password = "DB-Password-Canary-98765".toCharArray();
        final char[] wrongPassword = "Wrong-Password-Canary-00000".toCharArray();
        final String databaseFile = createH2Database("gateway-boot", password);
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext clientContext =
                RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));

        final List<String> logMessages = Collections.synchronizedList(new ArrayList<>());
        final Logger rootLogger = Logger.getLogger("");
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord record) {
                logMessages.add(new SimpleFormatter().format(record));
            }

            @Override
            public void flush() {
                // no-op
            }

            @Override
            public void close() {
                // no-op
            }
        };
        rootLogger.addHandler(capture);
        try {
            final ServerHandle handle = startServer(databaseFile, password, limits);

            final Engine wrongEngine = EngineFactory.bootClientEngine(EngineFactory.LOCALHOST, handle.port,
                    wrongPassword, EngineFactory.DEFAULT, clientContext);
            assertNull(wrongEngine, "wrong database password must not produce an engine");
            assertNull(EngineFactory.getEngine(EngineFactory.DEFAULT));
            assertNull(ServerHandle.failureOf(handle));

            final Engine engine = EngineFactory.bootClientEngine(EngineFactory.LOCALHOST, handle.port,
                    password, EngineFactory.DEFAULT, clientContext);
            assertNotNull(engine, "correct database password must establish the secure remote client");
            assertNotNull(EngineFactory.getEngine(EngineFactory.DEFAULT));

            final String capturedLogs = String.join("\n", logMessages);
            assertFalse(capturedLogs.contains(new String(password)),
                    "database password must not appear in logs");
            assertFalse(capturedLogs.contains(new String(wrongPassword)),
                    "wrong database password must not appear in logs");
        } finally {
            rootLogger.removeHandler(capture);
        }
    }

    @Test
    void jdbcTunnelIsLoopbackOnlyAndDatabaseAttemptThrottleBlocksBursts() throws Exception {
        final char[] password = "Correct-DB-Password-123".toCharArray();
        final char[] wrongPassword = "Wrong-DB-Password-456".toCharArray();
        final String databaseFile = createH2Database("gateway-throttle", password);
        final RemoteLimits limits = throttleLimits();
        final RemoteSecurityContext clientContext =
                RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));
        final ServerHandle handle = startServer(databaseFile, password, limits);

        final RemoteJdbcClientTunnel tunnel =
                new RemoteJdbcClientTunnel("localhost", handle.port, clientContext);
        tunnel.start();
        try {
            assertTrue(tunnel.getBindAddress().isLoopbackAddress(),
                    "local JDBC tunnel must bind only to loopback");
            final int tunnelPort = tunnel.getLocalPort();
            assertTrue(tunnelPort > 0);

            assertThrows(SQLException.class, () -> {
                try (Connection ignored = connectThroughTunnel(tunnelPort, wrongPassword)) {
                    // expected to fail
                }
            });
            assertThrows(SQLException.class, () -> {
                try (Connection ignored = connectThroughTunnel(tunnelPort, wrongPassword)) {
                    // expected to fail
                }
            });

            // The burst is exhausted: even valid credentials are briefly rejected by the gateway throttle
            assertThrows(SQLException.class, () -> {
                try (Connection ignored = connectThroughTunnel(tunnelPort, password)) {
                    // expected to fail while throttled
                }
            });

            Thread.sleep(3300L);
            try (Connection connection = connectThroughTunnel(tunnelPort, password);
                 Statement statement = connection.createStatement()) {
                assertTrue(statement.execute("SELECT 1"));
                assertTrue(connection.isValid(2));
            }
        } finally {
            tunnel.close();
        }

        assertThrows(IOException.class, () -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),
                        tunnel.getLocalPort()), 1000);
            }
        });

        // A plaintext connection to the public database port is never served
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), handle.port), 2000);
            socket.setSoTimeout(2000);
            final ByteArrayOutputStream received = new ByteArrayOutputStream();
            try {
                socket.getOutputStream().write("JGNASH-FRAME/1 C DATA 00000000000000000000000000000000 1 DATA\n"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                int value;
                while ((value = socket.getInputStream().read()) >= 0) {
                    received.write(value);
                }
            } catch (final SocketTimeoutException e) {
                throw new AssertionError("plaintext connection to the JDBC gateway must be closed");
            } catch (final IOException expected) {
                // reset/closed is acceptable
            }
            final byte[] data = received.toByteArray();
            assertTrue(data.length == 0 || data[0] == 21,
                    "gateway must not serve plaintext application data");
        }
    }

    private static final class ServerHandle implements AutoCloseable {

        private final String databaseFile;
        private final int port;
        private final char[] password;
        private final RemoteSecurityConfig securityConfig;
        private final JpaNetworkServer networkServer = new JpaNetworkServer();
        private final AtomicBoolean running = new AtomicBoolean(false);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private Thread thread;

        private ServerHandle(final String databaseFile, final int port, final char[] password,
                             final RemoteSecurityConfig securityConfig) {
            this.databaseFile = databaseFile;
            this.port = port;
            this.password = password;
            this.securityConfig = securityConfig;
        }

        private void start() throws Exception {
            thread = new Thread(() -> {
                try {
                    networkServer.startServer(databaseFile, port, password, securityConfig,
                            () -> running.set(true));
                } catch (final Throwable t) {
                    failure.set(t);
                }
            }, "SecureJdbcGatewayTestServer");
            thread.setDaemon(true);
            thread.start();
            await().atMost(30, TimeUnit.SECONDS).until(() -> running.get() || failure.get() != null);
            if (failure.get() != null) {
                throw new AssertionError("server failed to start", failure.get());
            }
            assertTrue(running.get());
        }

        private static Throwable failureOf(final ServerHandle handle) {
            return handle.failure.get();
        }

        @Override
        public void close() throws Exception {
            networkServer.stopServer();
            if (thread != null) {
                thread.join(TimeUnit.SECONDS.toMillis(20));
            }
            assertFalse(thread != null && thread.isAlive(), "server thread should stop");
        }
    }
}
