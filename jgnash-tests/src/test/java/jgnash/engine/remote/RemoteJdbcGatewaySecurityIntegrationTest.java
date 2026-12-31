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
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
import jgnash.engine.jpa.JpaHsqlDataStore;
import jgnash.engine.jpa.JpaNetworkServer;
import jgnash.engine.jpa.SqlUtils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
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

    private String createHsqlDatabase(final String name) throws Exception {
        final Path file = tempDir.resolve(name + JpaHsqlDataStore.FILE_EXT);
        EngineFactory.bootLocalEngine(file.toString(), EngineFactory.DEFAULT, EngineFactory.EMPTY_PASSWORD,
                DataStoreType.HSQL_DATABASE);
        EngineFactory.getEngine(EngineFactory.DEFAULT).setCreateBackups(false);
        EngineFactory.closeEngine(EngineFactory.DEFAULT);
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

    @Test
    void tunnelCloseWaitsForAcceptorAndRestartDoesNotReuseOldListener() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext clientContext =
                RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));
        final CountDownLatch gateEntered = new CountDownLatch(1);
        final CountDownLatch releaseGate = new CountDownLatch(1);
        final CountDownLatch secondCaptured = new CountDownLatch(1);
        final CountDownLatch releaseSecond = new CountDownLatch(1);
        final RemoteJdbcClientTunnel tunnel = new RemoteJdbcClientTunnel("localhost", 1, clientContext,
                () -> {
                    gateEntered.countDown();
                    releaseGate.await();
                },
                () -> {
                    if ("SecureTunnelCloserTwo".equals(Thread.currentThread().getName())) {
                        secondCaptured.countDown();
                        try {
                            releaseSecond.await();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
        final Thread firstCloser = new Thread(tunnel::close, "SecureTunnelCloserOne");
        final Thread secondCloser = new Thread(tunnel::close, "SecureTunnelCloserTwo");
        final AtomicReference<Throwable> startFailure = new AtomicReference<>();
        final Thread starter = new Thread(() -> {
            try {
                tunnel.start();
            } catch (final Throwable t) {
                startFailure.set(t);
            }
        }, "SecureTunnelRestarter");
        try {
            tunnel.start();
            final ServerSocket oldListener = tunnel.activeListenerForTest();
            final int oldPort = tunnel.getLocalPort();

            firstCloser.start();
            assertTrue(gateEntered.await(5, TimeUnit.SECONDS),
                    "acceptor must reach the teardown gate after close");
            assertTrue(firstCloser.isAlive(), "first close must wait for acceptor teardown");
            assertThrows(IOException.class, () -> connectLocalPort(oldPort),
                    "listener must be closed before acceptor teardown completes");

            secondCloser.start();
            assertTrue(secondCaptured.await(5, TimeUnit.SECONDS),
                    "second closer must capture the old generation before waiting");
            assertTrue(secondCloser.isAlive(), "second closer must wait for the old teardown");

            releaseGate.countDown();
            firstCloser.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(firstCloser.isAlive(), "first closer must complete once the gate is released");

            // Let the restart win the ordering before the prior-generation closer resumes; the
            // second closer captured the old generation and must not close the replacement.
            starter.start();
            starter.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(starter.isAlive(), "restart must complete after old teardown");
            assertNull(startFailure.get(), "restart after teardown must succeed");
            releaseSecond.countDown();
            secondCloser.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(secondCloser.isAlive(), "prior-generation closer must return after restart");

            final ServerSocket newListener = tunnel.activeListenerForTest();
            assertNotNull(newListener, "prior-generation close must not close the restarted tunnel");
            assertNotSame(oldListener, newListener, "restart must install a new listener");
            assertTrue(oldListener.isClosed(), "old listener must stay closed after restart");
            assertFalse(newListener.isClosed());
            assertTrue(secondCloser.getState() == Thread.State.TERMINATED);
            final int newPort = tunnel.getLocalPort();
            try (Socket accepted = new Socket()) {
                accepted.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), newPort), 1000);
            }
            tunnel.close();
            assertThrows(IOException.class, () -> connectLocalPort(newPort),
                    "restarted tunnel close must refuse new connections on return");
        } finally {
            releaseGate.countDown();
            releaseSecond.countDown();
            tunnel.close();
        }
    }

    private static void connectLocalPort(final int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 1000);
        }
    }

    @Test
    void internalDatabaseBackendsBindOnlyToLoopback() throws Exception {
        final char[] password = "Loopback-DB-Password-123".toCharArray();
        final String h2File = createH2Database("gateway-h2-loopback", password);
        final ServerHandle h2Handle = startServer(h2File, password, bootLimits());
        final Field backendField = JpaNetworkServer.class.getDeclaredField("databaseBackend");
        backendField.setAccessible(true);
        final Object h2Backend = backendField.get(h2Handle.networkServer);
        final Field h2Field = h2Backend.getClass().getDeclaredField("h2Server");
        h2Field.setAccessible(true);
        final Object h2Server = h2Field.get(h2Backend);
        final Object h2Service = h2Server.getClass().getMethod("getService").invoke(h2Server);
        final Field socketField = Class.forName("org.h2.server.TcpServer").getDeclaredField("serverSocket");
        socketField.setAccessible(true);
        final ServerSocket h2Socket = (ServerSocket) socketField.get(h2Service);
        assertTrue(h2Socket.getInetAddress().isLoopbackAddress(),
                "internal H2 backend must bind only to loopback");
        final int h2Port = (int) h2Service.getClass().getMethod("getPort").invoke(h2Service);
        assertEquals(h2Socket.getLocalPort(), h2Port, "H2 port must match the actual loopback listener");
        final Map<?, ?> h2Servers = h2Servers();
        assertTrue(h2Servers.containsKey(h2Port),
                "running H2 backend must be registered under its actual loopback port");
        h2Handle.close();
        serverHandle = null;
        await().atMost(5, TimeUnit.SECONDS).until(() -> !h2Servers.containsKey(h2Port));

        final String hsqlFile = createHsqlDatabase("gateway-hsql-loopback");
        final ServerHandle hsqlHandle = startServer(hsqlFile, EngineFactory.EMPTY_PASSWORD, bootLimits());
        final Object hsqlBackend = backendField.get(hsqlHandle.networkServer);
        final Field hsqlField = hsqlBackend.getClass().getDeclaredField("hsqlServer");
        hsqlField.setAccessible(true);
        final Object hsqlServer = hsqlField.get(hsqlBackend);
        final Field hsqlSocketField = hsqlServer.getClass().getDeclaredField("socket");
        hsqlSocketField.setAccessible(true);
        final ServerSocket hsqlSocket = (ServerSocket) hsqlSocketField.get(hsqlServer);
        assertNotNull(hsqlSocket, "internal HSQLDB backend must expose its bound listener");
        assertTrue(hsqlSocket.getInetAddress().isLoopbackAddress(),
                "internal HSQLDB backend listener must bind only to loopback");
        assertEquals("127.0.0.1", hsqlSocket.getInetAddress().getHostAddress());
        assertEquals("127.0.0.1", hsqlServer.getClass().getMethod("getAddress").invoke(hsqlServer),
                "internal HSQLDB backend must configure loopback only");
        hsqlHandle.close();
        serverHandle = null;
        final int shutdownState = Class.forName("org.hsqldb.server.ServerConstants")
                .getField("SERVER_STATE_SHUTDOWN").getInt(null);
        assertEquals(shutdownState,
                hsqlServer.getClass().getMethod("getState").invoke(hsqlServer),
                "internal HSQLDB backend must be fully shut down before server cleanup returns");
        assertTrue(hsqlSocket.isClosed(), "internal HSQLDB listener must be closed by synchronous shutdown");
        final String hsqlBase = hsqlFile.substring(0, hsqlFile.length() - ".script".length());
        assertFalse(Files.exists(Path.of(hsqlBase + ".lck")),
                "internal HSQLDB catalog lock file must be released by synchronous cleanup");
        assertFalse(Files.exists(Path.of(hsqlBase + ".log")),
                "internal HSQLDB log file must be closed by synchronous cleanup");
    }

    @Test
    void failedLoopbackH2StartLeavesNoListenerOrManagementEntry() throws Exception {
        final Class<?> loopbackClass = Class.forName("jgnash.engine.jpa.JpaNetworkServer$LoopbackH2TcpServer");
        final Constructor<?> constructor = loopbackClass.getDeclaredConstructor();
        constructor.setAccessible(true);
        final Object service = constructor.newInstance();
        final Class<?> h2TcpServer = Class.forName("org.h2.server.TcpServer");
        final Field passwordField = h2TcpServer.getDeclaredField("managementPassword");
        passwordField.setAccessible(true);
        passwordField.set(service, null);
        final Method init = loopbackClass.getMethod("init", String[].class);
        init.setAccessible(true);
        init.invoke(service, (Object) new String[]{"-tcpPort", "0"});
        final Method start = loopbackClass.getMethod("start");
        start.setAccessible(true);
        final InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> start.invoke(service));
        assertNotNull(failure.getCause(), "failed H2 startup must report its cause");
        final Field portField = h2TcpServer.getDeclaredField("port");
        portField.setAccessible(true);
        final int boundPort = portField.getInt(service);
        assertTrue(boundPort > 0, "H2 assigned a loopback port before the simulated failure");
        final Field socketField = h2TcpServer.getDeclaredField("serverSocket");
        socketField.setAccessible(true);
        assertNull(socketField.get(service), "failed H2 startup must clear its listener socket");
        assertFalse(h2Servers().containsKey(boundPort),
                "failed H2 startup must not leave a management registry entry");
        try (ServerSocket probe = new ServerSocket()) {
            probe.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), boundPort));
        }
    }

    @Test
    void h2WrapperStartFailureUnwindsStartedService() throws Exception {
        final Class<?> serviceInterface = Class.forName("org.h2.server.Service");
        final AtomicBoolean started = new AtomicBoolean(false);
        final AtomicBoolean stopped = new AtomicBoolean(false);
        final InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "start" -> {
                started.set(true);
                yield null;
            }
            case "stop" -> {
                stopped.set(true);
                yield null;
            }
            case "getURL" -> "tcp://127.0.0.1:1";
            case "getName" -> "TCP server";
            case "isDaemon" -> throw new IllegalStateException("simulated readiness failure");
            case "getPort" -> 1;
            case "isRunning" -> false;
            default -> null;
        };
        final Object service = Proxy.newProxyInstance(serviceInterface.getClassLoader(),
                new Class<?>[]{serviceInterface}, handler);
        final Method startH2Server =
                JpaNetworkServer.class.getDeclaredMethod("startH2Server", serviceInterface, String[].class);
        startH2Server.setAccessible(true);
        final InvocationTargetException failure = assertThrows(InvocationTargetException.class,
                () -> startH2Server.invoke(null, new Object[]{service, new String[]{"-tcpPort", "0"}}));
        assertTrue(started.get(), "service start must have been invoked before the simulated failure");
        assertTrue(stopped.get(), "wrapper start failure after service start must stop the service");
        assertEquals("simulated readiness failure", failure.getCause().getMessage());
    }

    private static Map<?, ?> h2Servers() throws Exception {
        final Field serversField = Class.forName("org.h2.server.TcpServer").getDeclaredField("SERVERS");
        serversField.setAccessible(true);
        return (Map<?, ?>) serversField.get(null);
    }

    @Test
    void databaseAttemptPermitIsReleasedAfterConnectionSetup() throws Exception {
        final char[] password = "Pool-DB-Password-123".toCharArray();
        final String databaseFile = createH2Database("gateway-pool", password);
        final RemoteLimits limits = RemoteLimits.builder()
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .maxDatabaseAttemptBurst(10)
                .databaseAttemptRefillMillis(60000)
                .maxDatabaseAttemptsInProgress(1)
                .databaseAttemptBackoffBaseMillis(10)
                .databaseAttemptBackoffMaxMillis(10)
                .build();
        final RemoteSecurityContext clientContext =
                RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));
        final ServerHandle handle = startServer(databaseFile, password, limits);
        final RemoteJdbcClientTunnel tunnel =
                new RemoteJdbcClientTunnel("localhost", handle.port, clientContext);
        tunnel.start();
        try (Connection first = connectThroughTunnel(tunnel.getLocalPort(), password);
             Statement statement = first.createStatement()) {
            assertTrue(statement.execute("SELECT 1"));
            try (Connection second = connectThroughTunnel(tunnel.getLocalPort(), password);
                 Statement secondStatement = second.createStatement()) {
                assertTrue(secondStatement.execute("SELECT 1"),
                        "established connection must not consume in-progress attempt capacity");
                assertTrue(first.isValid(2));
                assertTrue(second.isValid(2));
            }
        } finally {
            tunnel.close();
        }
    }

    @Test
    void jdbcRelayAppliesBoundedBackpressureInBothDirections() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final RemoteConnectionLimiter limiter = new RemoteConnectionLimiter(limits);
        final RemoteDatabaseAttemptThrottle throttle = new RemoteDatabaseAttemptThrottle(limits);
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, limiter, throttle);
            gateway.start();
            try {
                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    final byte[] chunk = new byte[64 * 1024];
                    final AtomicBoolean completed = new AtomicBoolean(false);
                    final AtomicReference<Throwable> failure = new AtomicReference<>();
                    final Thread writer = new Thread(() -> {
                        try {
                            for (int i = 0; i < 256; i++) {
                                client.sendRaw(chunk);
                            }
                            completed.set(true);
                        } catch (final Throwable t) {
                            failure.set(t);
                        }
                    }, "GatewayClientFlood");
                    writer.setDaemon(true);
                    writer.start();
                    Thread.sleep(3000L);
                    assertFalse(completed.get(),
                            "gateway must not absorb unbounded client data when the backend stalls");
                    assertTrue(failure.get() != null || writer.isAlive(),
                            "client flood must either fail or block under backpressure");
                    peer.close();
                    writer.join(TimeUnit.SECONDS.toMillis(5));
                    if (writer.isAlive()) {
                        client.close();
                        writer.join(TimeUnit.SECONDS.toMillis(5));
                    }
                    assertFalse(writer.isAlive(), "client flood writer must stop after disconnect");
                }

                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    final byte[] chunk = new byte[64 * 1024];
                    final AtomicBoolean completed = new AtomicBoolean(false);
                    final AtomicReference<Throwable> failure = new AtomicReference<>();
                    final Thread writer = new Thread(() -> {
                        try {
                            for (int i = 0; i < 256; i++) {
                                peer.getOutputStream().write(chunk);
                                peer.getOutputStream().flush();
                            }
                            completed.set(true);
                        } catch (final Throwable t) {
                            failure.set(t);
                        }
                    }, "GatewayBackendFlood");
                    writer.setDaemon(true);
                    writer.start();
                    Thread.sleep(3000L);
                    assertFalse(completed.get(),
                            "gateway must not absorb unbounded backend data when the client stalls");
                    assertTrue(failure.get() != null || writer.isAlive(),
                            "backend flood must either fail or block under backpressure");
                    client.close();
                    writer.join(TimeUnit.SECONDS.toMillis(5));
                    if (writer.isAlive()) {
                        peer.close();
                        writer.join(TimeUnit.SECONDS.toMillis(5));
                    }
                    assertFalse(writer.isAlive(), "backend flood writer must stop after disconnect");
                }
            } finally {
                gateway.stop();
            }
        }
    }

    @Test
    void certificateIdentityFenceTerminatesActiveJdbcRelays() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits));
            gateway.start();
            try {
                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    assertFalse(client.isClosedByPeer());
                    assertTrue(gateway.fenceIdentity(support.fullClient.fingerprint(), 2000L),
                            "identity fence must terminate and await active relay teardown");
                    await().atMost(5, TimeUnit.SECONDS).until(client::isClosedByPeer);
                    assertTrue(client.isClosedByPeer(), "fenced relay must close the TLS frontend");
                    peer.setSoTimeout(2000);
                    assertEquals(-1, peer.getInputStream().read(),
                            "fenced relay must close the backend socket");
                }
                assertTrue(gateway.fenceIdentity(support.fullClient.fingerprint(), 2000L),
                        "fencing with no active relays must succeed");
            } finally {
                gateway.stop();
            }
        }
    }

    private RemoteSecurityTestSupport.RawTlsClient connectRawGatewayClient(final int gatewayPort) throws Exception {
        return new RemoteSecurityTestSupport.RawTlsClient("localhost", gatewayPort,
                support.sslContext(support.fullClient, support.clientTrustStore, "TLSv1.3"));
    }

    @Test
    void identityFenceTerminatesLiveJdbcTransactionBeforeConfirmation() throws Exception {
        final char[] password = "Fence-Live-DB-Password-123".toCharArray();
        final String databaseFile = createH2Database("gateway-fence-live-tx", password);
        final RemoteLimits limits = bootLimits();
        final ServerHandle handle = startServer(databaseFile, password, limits);
        final RemoteSecurityContext clientContext =
                RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));
        final Field gatewayField = JpaNetworkServer.class.getDeclaredField("jdbcGateway");
        gatewayField.setAccessible(true);
        final RemoteJdbcGateway gateway = (RemoteJdbcGateway) gatewayField.get(handle.networkServer);

        final RemoteJdbcClientTunnel tunnel =
                new RemoteJdbcClientTunnel("localhost", handle.port, clientContext);
        tunnel.start();
        Connection connection = null;
        try {
            connection = connectThroughTunnel(tunnel.getLocalPort(), password);
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE FENCE_PROBE(ID INT)");
            }
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO FENCE_PROBE VALUES (1)");
            }
            final Connection live = connection;
            assertTrue(gateway.fenceIdentity(support.fullClient.fingerprint(), 5000L),
                    "identity fence must confirm termination of the active database session");
            assertThrows(SQLException.class, () -> {
                try (Statement statement = live.createStatement()) {
                    statement.execute("SELECT 1");
                }
            }, "fence must terminate the relayed JDBC connection");
        } finally {
            if (connection != null) {
                try {
                    connection.close();
                } catch (final SQLException ignored) {
                    // relay already closed by fence
                }
            }
            tunnel.close();
        }

        final RemoteJdbcClientTunnel secondTunnel =
                new RemoteJdbcClientTunnel("localhost", handle.port, clientContext);
        secondTunnel.start();
        try (Connection verify = connectThroughTunnel(secondTunnel.getLocalPort(), password);
             Statement statement = verify.createStatement()) {
            try (var resultSet = statement.executeQuery("SELECT COUNT(*) FROM FENCE_PROBE")) {
                assertTrue(resultSet.next());
                assertEquals(0, resultSet.getInt(1),
                        "fenced backend session must roll back its uncommitted transaction");
            }
        } finally {
            secondTunnel.close();
        }
    }

    @Test
    void identityFenceRetainsMarkerUntilBackendSessionBarrierConfirmsAndCoalescesCallbacks() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final AtomicBoolean backendTerminated = new AtomicBoolean(false);
            final AtomicInteger barrierCalls = new AtomicInteger();
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits), localPort -> {
                        if (localPort > 0) {
                            barrierCalls.incrementAndGet();
                        }
                        return backendTerminated.get();
                    });
            gateway.start();
            try {
                final CountDownLatch confirmedFirst = new CountDownLatch(1);
                final CountDownLatch confirmedSecond = new CountDownLatch(1);
                final CountDownLatch failedFirst = new CountDownLatch(1);
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    assertFalse(client.isClosedByPeer());
                    gateway.fenceIdentity(support.fullClient.fingerprint(), 150L,
                            confirmedFirst::countDown, error -> {
                                failure.set(error);
                                failedFirst.countDown();
                            });
                    gateway.fenceIdentity(support.fullClient.fingerprint(), 150L,
                            confirmedSecond::countDown, error -> {
                                // coalesced failure callback
                            });
                    assertTrue(failedFirst.await(5, TimeUnit.SECONDS),
                            "fence timeout must report failure while backend work remains");
                    assertTrue(failure.get() instanceof TimeoutException);
                    assertTrue(confirmedFirst.await(100, TimeUnit.MILLISECONDS) == false,
                            "unconfirmed backend work must not release the fence");
                    assertTrue(confirmedSecond.await(100, TimeUnit.MILLISECONDS) == false);
                    await().atMost(5, TimeUnit.SECONDS).until(client::isClosedByPeer);
                    assertEquals(-1, peer.getInputStream().read(),
                            "fence must close the backend socket even before confirmation");
                    try (RemoteSecurityTestSupport.RawTlsClient fenced = connectRawGatewayClient(gatewayPort)) {
                        await().atMost(5, TimeUnit.SECONDS).until(fenced::isClosedByPeer);
                    }
                    assertTrue(barrierCalls.get() > 0,
                            "fence confirmation must consult the backend session barrier");
                    backendTerminated.set(true);
                    assertTrue(confirmedFirst.await(5, TimeUnit.SECONDS),
                            "confirmed backend termination must release coalesced fence callbacks");
                    assertTrue(confirmedSecond.await(5, TimeUnit.SECONDS));
                }

                // After confirmation the fence marker must be removed so a fresh relay is admitted.
                RemoteSecurityTestSupport.RawTlsClient accepted = null;
                Socket acceptedPeer = null;
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline && accepted == null) {
                    backend.setSoTimeout(250);
                    RemoteSecurityTestSupport.RawTlsClient candidate = connectRawGatewayClient(gatewayPort);
                    try {
                        acceptedPeer = backend.accept();
                        accepted = candidate;
                    } catch (final SocketTimeoutException e) {
                        candidate.close();
                        Thread.sleep(50L);
                    }
                }
                assertNotNull(accepted, "confirmed fence must be removed before admitting new relays");
                try {
                    assertFalse(accepted.isClosedByPeer());
                    assertNotNull(acceptedPeer);
                } finally {
                    accepted.close();
                    acceptedPeer.close();
                }
            } finally {
                gateway.stop();
            }
        }
    }

    @Test
    void stoppedGatewayFailsPendingFenceWithoutConfirmationOrPolling() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final AtomicBoolean backendTerminated = new AtomicBoolean(false);
            final AtomicInteger barrierCalls = new AtomicInteger();
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits), localPort -> {
                        if (localPort > 0) {
                            barrierCalls.incrementAndGet();
                        }
                        return backendTerminated.get();
                    });
            gateway.start();
            try {
                final CountDownLatch confirmed = new CountDownLatch(1);
                final CountDownLatch failed = new CountDownLatch(1);
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    assertFalse(client.isClosedByPeer());
                    gateway.fenceIdentity(support.fullClient.fingerprint(), 60_000L,
                            confirmed::countDown, error -> {
                                failure.set(error);
                                failed.countDown();
                            });
                    await().atMost(5, TimeUnit.SECONDS).until(() -> barrierCalls.get() > 0);
                    gateway.stop();
                    assertTrue(failed.await(5, TimeUnit.SECONDS),
                            "gateway shutdown must fail an unconfirmed identity fence");
                    assertTrue(failure.get() instanceof IllegalStateException,
                            "shutdown fence failure must report a terminal error: " + failure.get());
                    assertFalse(confirmed.await(200, TimeUnit.MILLISECONDS),
                            "shutdown must never confirm an unresolved identity fence");
                    await().atMost(5, TimeUnit.SECONDS).until(client::isClosedByPeer);
                    Thread.sleep(150L);
                    final int settledCalls = barrierCalls.get();
                    Thread.sleep(200L);
                    assertEquals(settledCalls, barrierCalls.get(),
                            "shutdown must end barrier polling without spinning");
                }
            } finally {
                gateway.stop();
            }
        }
    }

    @Test
    void terminalBarrierFailureEndsFenceWithoutConfirmationAndRetainsMarker() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final AtomicInteger barrierCalls = new AtomicInteger();
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits), localPort -> {
                        if (localPort > 0) {
                            barrierCalls.incrementAndGet();
                        }
                        throw new IOException("simulated backend barrier failure");
                    });
            gateway.start();
            try {
                final CountDownLatch confirmed = new CountDownLatch(1);
                final CountDownLatch failed = new CountDownLatch(1);
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    assertFalse(client.isClosedByPeer());
                    gateway.fenceIdentity(support.fullClient.fingerprint(), 60_000L,
                            confirmed::countDown, error -> {
                                failure.set(error);
                                failed.countDown();
                            });
                    assertTrue(failed.await(5, TimeUnit.SECONDS),
                            "a terminal barrier failure must fail the fence promptly");
                    assertTrue(failure.get() instanceof IOException,
                            "barrier failure must be reported: " + failure.get());
                    assertFalse(confirmed.await(200, TimeUnit.MILLISECONDS),
                            "a terminal barrier failure must never confirm the fence");
                    await().atMost(5, TimeUnit.SECONDS).until(client::isClosedByPeer);
                    Thread.sleep(100L);
                    final int settledCalls = barrierCalls.get();
                    Thread.sleep(150L);
                    assertEquals(settledCalls, barrierCalls.get(),
                            "a terminal barrier failure must stop the fence worker without retrying");
                }
                try (RemoteSecurityTestSupport.RawTlsClient fenced = connectRawGatewayClient(gatewayPort)) {
                    await().atMost(5, TimeUnit.SECONDS).until(fenced::isClosedByPeer);
                }
            } finally {
                gateway.stop();
            }
        }
    }

    @Test
    void fenceCallbackAndRelayTerminationCapacityAreBounded() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final AtomicBoolean backendTerminated = new AtomicBoolean(false);
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits), localPort -> backendTerminated.get());
            gateway.start();
            try {
                final Method reserve = RemoteJdbcGateway.class.getDeclaredMethod("reservePendingTermination");
                reserve.setAccessible(true);
                final Method release = RemoteJdbcGateway.class.getDeclaredMethod("releasePendingTermination");
                release.setAccessible(true);
                int reserved = 0;
                try {
                    while ((boolean) reserve.invoke(gateway)) {
                        reserved++;
                    }
                    assertEquals(64, reserved,
                            "outstanding relay teardown must be bounded independently of live sockets");
                    try (RemoteSecurityTestSupport.RawTlsClient rejected =
                                 connectRawGatewayClient(gatewayPort)) {
                        await().atMost(5, TimeUnit.SECONDS).until(rejected::isClosedByPeer);
                    }
                } finally {
                    for (int i = 0; i < reserved; i++) {
                        release.invoke(gateway);
                    }
                }

                final CountDownLatch confirmed = new CountDownLatch(1);
                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    assertFalse(client.isClosedByPeer());
                    final AtomicInteger overflowCallbacks = new AtomicInteger();
                    final AtomicReference<Throwable> overflowError = new AtomicReference<>();
                    for (int i = 0; i < 70; i++) {
                        gateway.fenceIdentity(support.fullClient.fingerprint(), 60_000L, null, error -> {
                            if (error.getMessage() != null
                                    && error.getMessage().contains("Too many pending JDBC identity fence callbacks")) {
                                overflowError.set(error);
                                overflowCallbacks.incrementAndGet();
                            }
                        });
                    }
                    assertEquals(6, overflowCallbacks.get(),
                            "retained fence callbacks must be bounded and reject excess callbacks");
                    assertNotNull(overflowError.get());
                    assertFalse(confirmed.await(100, TimeUnit.MILLISECONDS));
                    gateway.stop();
                    await().atMost(5, TimeUnit.SECONDS).until(client::isClosedByPeer);
                }
            } finally {
                gateway.stop();
            }
        }
    }

    @Test
    void relayTeardownAndShutdownDoNotRequireGatewayMonitor() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        final AtomicInteger barrierCalls = new AtomicInteger();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits), localPort -> {
                        if (localPort > 0) {
                            barrierCalls.incrementAndGet();
                        }
                        return false;
                    });
            gateway.start();
            final CountDownLatch monitorHeld = new CountDownLatch(1);
            final CountDownLatch releaseMonitor = new CountDownLatch(1);
            final Thread monitorHolder = new Thread(() -> {
                synchronized (gateway) {
                    monitorHeld.countDown();
                    try {
                        releaseMonitor.await(20, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }, "gateway-monitor-holder");
            monitorHolder.setDaemon(true);
            monitorHolder.start();
            try {
                assertTrue(monitorHeld.await(5, TimeUnit.SECONDS));
                final RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                try (Socket peer = backend.accept()) {
                    assertFalse(client.isClosedByPeer());
                    client.close();
                    await().atMost(5, TimeUnit.SECONDS).until(() -> barrierCalls.get() > 0);

                    final Thread stopper = new Thread(gateway::stop, "gateway-stop-under-monitor");
                    stopper.setDaemon(true);
                    stopper.start();
                    stopper.join(5_000L);
                    assertFalse(stopper.isAlive(),
                            "gateway shutdown must not require the gateway monitor or block on teardown scheduling");
                }
            } finally {
                releaseMonitor.countDown();
                monitorHolder.join(3_000L);
                gateway.stop();
            }
        }
    }

    @Test
    void overlappingGatewayRestartIsSerializedWithFullTeardown() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits), localPort -> false);
            gateway.start();
            try {
                final Field lockField = RemoteJdbcGateway.class.getDeclaredField("identityFenceLock");
                lockField.setAccessible(true);
                final Object identityFenceLock = lockField.get(gateway);
                final CountDownLatch lockHeld = new CountDownLatch(1);
                final CountDownLatch releaseLock = new CountDownLatch(1);
                final Thread lockHolder = new Thread(() -> {
                    synchronized (identityFenceLock) {
                        lockHeld.countDown();
                        try {
                            releaseLock.await(20, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }, "gateway-identity-fence-lock-holder");
                lockHolder.setDaemon(true);
                lockHolder.start();
                assertTrue(lockHeld.await(5, TimeUnit.SECONDS));

                final AtomicReference<Throwable> stopFailure = new AtomicReference<>();
                final AtomicReference<Throwable> startFailure = new AtomicReference<>();
                final Thread stopper = new Thread(() -> {
                    try {
                        gateway.stop();
                    } catch (final Throwable t) {
                        stopFailure.set(t);
                    }
                }, "gateway-overlap-stop");
                stopper.setDaemon(true);
                stopper.start();
                await().atMost(5, TimeUnit.SECONDS).until(() -> {
                    if (stopper.getState() != Thread.State.BLOCKED) {
                        return false;
                    }
                    for (final StackTraceElement element : stopper.getStackTrace()) {
                        if (RemoteJdbcGateway.class.getName().equals(element.getClassName())
                                && "stop".equals(element.getMethodName())) {
                            return true;
                        }
                    }
                    return false;
                });

                final Thread starter = new Thread(() -> {
                    try {
                        gateway.start();
                    } catch (final Throwable t) {
                        startFailure.set(t);
                    }
                }, "gateway-overlap-start");
                starter.setDaemon(true);
                starter.start();
                final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400);
                while (System.nanoTime() < deadline && starter.isAlive()) {
                    Thread.sleep(10L);
                }
                assertTrue(starter.isAlive(),
                        "start must wait for overlapping stop to drain Netty and clear shared state");
                assertTrue(stopper.isAlive());

                releaseLock.countDown();
                lockHolder.join(5_000L);
                stopper.join(5_000L);
                starter.join(5_000L);
                assertFalse(stopper.isAlive());
                assertFalse(starter.isAlive());
                assertNull(stopFailure.get());
                assertNull(startFailure.get());

                final CountDownLatch confirmed = new CountDownLatch(1);
                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    assertFalse(client.isClosedByPeer());
                    gateway.fenceIdentity(support.fullClient.fingerprint(), 60_000L,
                            confirmed::countDown, error -> { });
                    await().atMost(5, TimeUnit.SECONDS).until(client::isClosedByPeer);
                    assertFalse(confirmed.await(200, TimeUnit.MILLISECONDS),
                            "restarted gateway fence must see and terminate the live relay");
                }
            } finally {
                gateway.stop();
            }
        }
    }

    @Test
    void staleGatewayGenerationBarrierFailureDoesNotPoisonRestartedGateway() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final CountDownLatch barrierEntered = new CountDownLatch(1);
            final CountDownLatch releaseBarrier = new CountDownLatch(1);
            final CountDownLatch barrierReturned = new CountDownLatch(1);
            final AtomicInteger barrierCalls = new AtomicInteger();
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits), localPort -> {
                        if (localPort <= 0) {
                            return true;
                        }
                        if (barrierCalls.incrementAndGet() == 1) {
                            barrierEntered.countDown();
                            while (true) {
                                try {
                                    releaseBarrier.await();
                                    break;
                                } catch (final InterruptedException ignored) {
                                    // simulate a barrier that ignores shutdown interruption
                                }
                            }
                            barrierReturned.countDown();
                            throw new IOException("stale generation backend barrier failure");
                        }
                        return true;
                    });
            gateway.start();
            try {
                try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                     Socket peer = backend.accept()) {
                    assertFalse(client.isClosedByPeer());
                    gateway.fenceIdentity(support.fullClient.fingerprint(), 60_000L, () -> { }, error -> { });
                    assertTrue(barrierEntered.await(5, TimeUnit.SECONDS));
                    assertNotNull(peer);
                }
                gateway.stop();
                gateway.start();
                final Method reserve = RemoteJdbcGateway.class.getDeclaredMethod("reservePendingTermination");
                reserve.setAccessible(true);
                final Method release = RemoteJdbcGateway.class.getDeclaredMethod("releasePendingTermination");
                release.setAccessible(true);
                assertTrue((boolean) reserve.invoke(gateway),
                        "restarted gateway must accept a new teardown reservation");
                assertEquals(1, pendingTerminations(gateway));
                releaseBarrier.countDown();
                assertTrue(barrierReturned.await(5, TimeUnit.SECONDS));
                Thread.sleep(150L);
                assertEquals(1, pendingTerminations(gateway),
                        "stale generation fence completion must not consume restarted reservations");
                release.invoke(gateway);
                assertEquals(0, pendingTerminations(gateway));

                final CountDownLatch confirmed = new CountDownLatch(1);
                final AtomicReference<Throwable> failure = new AtomicReference<>();
                try (RemoteSecurityTestSupport.RawTlsClient fresh = connectRawGatewayClient(gatewayPort);
                     Socket freshPeer = backend.accept()) {
                    assertFalse(fresh.isClosedByPeer(),
                            "a stale generation barrier failure must not fence the restarted gateway");
                    assertNotNull(freshPeer);
                    gateway.fenceIdentity(support.fullClient.fingerprint(), 60_000L,
                            confirmed::countDown, failure::set);
                    assertTrue(confirmed.await(5, TimeUnit.SECONDS),
                            "restarted gateway fence must still confirm after stale barrier failure");
                    assertNull(failure.get());
                }
            } finally {
                releaseBarrier.countDown();
                gateway.stop();
            }
        }
    }

    @Test
    void admittedRelayTeardownIsReservedAtAdmissionDespiteCapacityPressure() throws Exception {
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityContext serverContext =
                RemoteSecurityContext.server(support.serverConfig(limits, support.defaultPolicy()));
        final int gatewayPort = RemoteSecurityTestSupport.freePort();
        final AtomicBoolean backendTerminated = new AtomicBoolean(false);
        final AtomicInteger barrierCalls = new AtomicInteger();
        try (ServerSocket backend = new ServerSocket()) {
            backend.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            backend.setSoTimeout(5000);
            final RemoteJdbcGateway gateway = new RemoteJdbcGateway(gatewayPort, "127.0.0.1",
                    backend.getLocalPort(), serverContext, new RemoteConnectionLimiter(limits),
                    new RemoteDatabaseAttemptThrottle(limits), localPort -> {
                        if (localPort > 0) {
                            barrierCalls.incrementAndGet();
                        }
                        return backendTerminated.get();
                    });
            gateway.start();
            final Method reserve = RemoteJdbcGateway.class.getDeclaredMethod("reservePendingTermination");
            reserve.setAccessible(true);
            final Method release = RemoteJdbcGateway.class.getDeclaredMethod("releasePendingTermination");
            release.setAccessible(true);
            int reserved = 0;
            try (RemoteSecurityTestSupport.RawTlsClient client = connectRawGatewayClient(gatewayPort);
                 Socket peer = backend.accept()) {
                assertFalse(client.isClosedByPeer());
                while ((boolean) reserve.invoke(gateway)) {
                    reserved++;
                }
                assertEquals(63, reserved,
                        "relay admission must already hold one teardown reservation");
                client.close();
                await().atMost(5, TimeUnit.SECONDS).until(() -> barrierCalls.get() > 0);
                backendTerminated.set(true);
                await().atMost(5, TimeUnit.SECONDS).until(
                        () -> pendingTerminations(gateway) == 63);

                for (int i = 0; i < reserved; i++) {
                    release.invoke(gateway);
                }
                reserved = 0;
                await().atMost(5, TimeUnit.SECONDS).until(
                        () -> pendingTerminations(gateway) == 0);

                try (RemoteSecurityTestSupport.RawTlsClient fresh = connectRawGatewayClient(gatewayPort);
                     Socket freshPeer = backend.accept()) {
                    Thread.sleep(150L);
                    assertFalse(fresh.isClosedByPeer(),
                            "ordinary close capacity pressure must not permanently fence the identity");
                    assertNotNull(freshPeer);
                }
            } finally {
                for (int i = 0; i < reserved; i++) {
                    release.invoke(gateway);
                }
                gateway.stop();
            }
        }
    }

    private static int pendingTerminations(final RemoteJdbcGateway gateway) throws Exception {
        final Field field = RemoteJdbcGateway.class.getDeclaredField("pendingRelayTerminations");
        field.setAccessible(true);
        return ((AtomicInteger) field.get(gateway)).get();
    }

    @Test
    void failedLaterServiceBindRollsBackEarlierListenersAndAllowsRestart() throws Exception {
        final char[] password = "Bind-Failure-Password-123".toCharArray();
        final String databaseFile = createH2Database("gateway-bind-failure", password);
        final RemoteLimits limits = bootLimits();
        final RemoteSecurityConfig config = support.serverConfig(limits, support.defaultPolicy());
        final int base = freePortBlock();
        final JpaNetworkServer failedServer = new JpaNetworkServer();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicBoolean running = new AtomicBoolean(false);
        try (ServerSocket blocker = new ServerSocket()) {
            // Bind the wildcard address because the Netty lock server binds the wildcard port;
            // macOS permits a specific-address socket alongside a wildcard one with SO_REUSEADDR.
            blocker.bind(new InetSocketAddress(base + 2));
            final Thread thread = new Thread(() -> {
                try {
                    failedServer.startServer(databaseFile, base, password, config, () -> running.set(true));
                } catch (final Throwable t) {
                    failure.set(t);
                }
            }, "SecureJdbcGatewayBindFailureTest");
            thread.setDaemon(true);
            try {
                thread.start();
                await().atMost(30, TimeUnit.SECONDS).until(
                        () -> failure.get() != null || running.get() || !thread.isAlive());
                stopAndJoinFinalServer(failedServer, thread);
                assertFalse(thread.isAlive(), "failed server startup must return");
                assertNotNull(failure.get(), "occupied lock port must fail server startup");
                try (ServerSocket freeCheck = new ServerSocket()) {
                    freeCheck.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), base));
                }
            } finally {
                stopAndJoinFinalServer(failedServer, thread);
            }
        }
        final ServerHandle restarted = new ServerHandle(databaseFile, base, password, config);
        restarted.start();
        restarted.close();
    }

    private static void stopAndJoinFinalServer(final JpaNetworkServer server, final Thread worker)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (worker.isAlive() && System.nanoTime() < deadline) {
            server.stopServer();
            worker.join(TimeUnit.MILLISECONDS.toMillis(250));
        }
        if (worker.isAlive()) {
            worker.interrupt();
            worker.join(TimeUnit.SECONDS.toMillis(1));
        }
        assertFalse(worker.isAlive(), "server startup worker must stop");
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
