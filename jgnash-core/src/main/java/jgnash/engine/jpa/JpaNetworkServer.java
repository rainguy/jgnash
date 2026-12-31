/*
 * jGnash, a personal finance application
 * Copyright (C) 2001-2021 Craig Cavanaugh
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package jgnash.engine.jpa;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;
import javax.persistence.Persistence;

import jgnash.engine.attachment.AttachmentManager;
import jgnash.engine.AttachmentUtils;
import jgnash.engine.DataStoreType;
import jgnash.engine.Engine;
import jgnash.engine.EngineException;
import jgnash.engine.EngineFactory;
import jgnash.engine.StoredObject;
import jgnash.engine.attachment.AttachmentTransferServer;
import jgnash.engine.concurrent.DistributedLockServer;
import jgnash.engine.concurrent.LockManager;
import jgnash.engine.message.LocalServerListener;
import jgnash.engine.message.MessageBusServer;
import jgnash.engine.remote.RemoteConnectionLimiter;
import jgnash.engine.remote.RemoteDatabaseAttemptThrottle;
import jgnash.engine.remote.RemoteJdbcGateway;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteSecurityConfig;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.util.DefaultDaemonThreadFactory;
import jgnash.util.DiagnosticRedactor;
import jgnash.util.FileMagic;
import jgnash.util.FileUtils;
import jgnash.util.LogUtil;

/**
 * Secure JPA network server.
 *
 * <p>Starts an internal loopback-only database backend, exposes only the TLS 1.3 mutually
 * authenticated JDBC gateway on the configured client port, and requires complete remote
 * security configuration (key store, trust store, and authorization policy) before starting.
 *
 * @author Craig Cavanaugh
 */
public class JpaNetworkServer {

    public static final int MESSAGE_SERVER_INCREMENT = 1;

    static final int LOCK_SERVER_INCREMENT = 2;

    static final int TRANSFER_SERVER_INCREMENT = 3;

    private static final int BACKUP_PERIOD = 2;

    private static final String SERVER_ENGINE = "server";

    private static final String LOOPBACK = "127.0.0.1";

    public static final int DEFAULT_PORT = 5300;

    private static final Logger logger = Logger.getLogger(JpaNetworkServer.class.getName());

    private volatile CountDownLatch stopLatch = new CountDownLatch(1);

    private volatile boolean dirty = false;

    private EntityManager em;

    private EntityManagerFactory factory;

    private Engine serverEngine;

    private DatabaseBackend databaseBackend;

    private RemoteJdbcGateway jdbcGateway;

    private DistributedLockServer distributedLockServer;

    private AttachmentTransferServer attachmentTransferServer;

    private MessageBusServer messageBusServer;

    private ScheduledExecutorService backupExecutor;

    private LocalServerListener localListener;

    private volatile Runnable runningCallback = null;

    private volatile boolean stopping = false;

    /**
     * Starts the secure network server and blocks until it is stopped.
     *
     * @param fileName database file name
     * @param port external client port (TLS JDBC gateway)
     * @param password database password
     * @param securityConfig server remote security configuration (required)
     * @throws EngineException thrown if the server or engine cannot be created
     */
    public void startServer(final String fileName, final int port, final char[] password,
                            final RemoteSecurityConfig securityConfig) throws EngineException {
        startServer(fileName, port, password, securityConfig, null);
    }

    public void startServer(final String fileName, final int port, final char[] password,
                            final RemoteSecurityConfig securityConfig, final Runnable callback)
            throws EngineException {
        if (securityConfig == null) {
            throw new EngineException("Remote security configuration is required to start the server");
        }
        if (securityConfig.role() != RemoteSecurityConfig.Role.SERVER) {
            throw new EngineException("Server remote security configuration is required to start the server");
        }
        final RemoteSecurityContext security;
        try {
            security = RemoteSecurityContext.server(securityConfig);
        } catch (final RemoteSecurityException e) {
            throw new EngineException("Invalid remote security configuration: " + e.getMessage());
        }
        if (password == null) {
            throw new EngineException("Database password is required");
        }

        final Path file = Paths.get(fileName);

        // create the base directory if needed
        if (!Files.exists(file)) {
            final Path parent = file.getParent();

            if (parent != null && !Files.exists(parent)) {
                try {
                    Files.createDirectories(parent);
                } catch (final IOException e) {
                    throw new EngineException("Could not create directory for file: " + parent);
                }
            }
        }

        final FileMagic.FileType type = FileMagic.magic(Paths.get(fileName));
        final DataStoreType dataStoreType;
        switch (type) {
            case h2:
                dataStoreType = DataStoreType.H2_DATABASE;
                break;
            case h2mv:
                dataStoreType = DataStoreType.H2MV_DATABASE;
                break;
            case hsql:
                dataStoreType = DataStoreType.HSQL_DATABASE;
                break;
            default:
                throw new EngineException("Not a valid file type for server usage");
        }

        this.runningCallback = callback;
        stopLatch = new CountDownLatch(1);
        stopping = false;
        run(dataStoreType, fileName, port, password, security);
    }

    /**
     * Starts the server and blocks until it is stopped.
     */
    private void run(final DataStoreType dataStoreType, final String fileName, final int port,
                     final char[] password, final RemoteSecurityContext security) throws EngineException {
        final RemoteLimits limits = security.limits();

        try {
            databaseBackend = startDatabaseBackend(dataStoreType, fileName);

            final RemoteConnectionLimiter limiter = new RemoteConnectionLimiter(limits);
            final RemoteDatabaseAttemptThrottle throttle = new RemoteDatabaseAttemptThrottle(limits);

            jdbcGateway = new RemoteJdbcGateway(port, LOOPBACK, databaseBackend.port(), security, limiter, throttle,
                    localPort -> !databaseBackend.hasActiveClientConnection(localPort));

            distributedLockServer = new DistributedLockServer(port + LOCK_SERVER_INCREMENT, security, limiter);
            distributedLockServer.setIdentityFence((fingerprint, confirmed, failed) -> {
                final RemoteJdbcGateway gateway = jdbcGateway;
                if (gateway == null) {
                    confirmed.run();
                    return;
                }
                gateway.fenceIdentity(fingerprint, 5_000L, confirmed, failed);
            });

            attachmentTransferServer = new AttachmentTransferServer(port + TRANSFER_SERVER_INCREMENT,
                    AttachmentUtils.getAttachmentDirectory(Paths.get(fileName)), security, limiter);

            messageBusServer = new MessageBusServer(port + MESSAGE_SERVER_INCREMENT, security, limiter);
            messageBusServer.setShutdownHandler(this::stopServer);

            final LockManager inProcessLockManager = distributedLockServer.getInProcessLockManager();
            final AttachmentManager attachmentManager = attachmentTransferServer.getAttachmentManager();

            serverEngine = createEngine(dataStoreType, databaseBackend.port(), password,
                    inProcessLockManager, attachmentManager);
            if (serverEngine == null) {
                throw new EngineException("Failed to create the engine");
            }

            // Migrate legacy attachment file names and ledger references before accepting clients
            // into the portable ASCII namespace enforced by the secure attachment channel.
            try {
                attachmentTransferServer.migrateLegacyAttachmentNames(serverEngine);
            } catch (final IOException e) {
                throw new EngineException("Unable to migrate legacy attachment names: " + e.getMessage());
            }

            jdbcGateway.start();
            if (!distributedLockServer.startServer()) {
                throw new EngineException("Failed to start the secure lock server");
            }
            if (!attachmentTransferServer.startServer()) {
                throw new EngineException("Failed to start the secure attachment server");
            }
            if (!messageBusServer.startServer(dataStoreType, fileName)) {
                throw new EngineException("Failed to start the secure Message Bus");
            }

            localListener = event -> dirty = true;
            messageBusServer.addLocalListener(localListener);

            final Engine engine = serverEngine;
            backupExecutor = Executors.newSingleThreadScheduledExecutor(
                    new DefaultDaemonThreadFactory("JPA Network Server Executor"));
            backupExecutor.scheduleWithFixedDelay(() -> {
                if (dirty) {
                    exportXML(engine, fileName);
                    EngineFactory.removeOldCompressedXML(fileName, engine.getRetainedBackupLimit());
                    dirty = false;
                }
            }, BACKUP_PERIOD, BACKUP_PERIOD, TimeUnit.HOURS);

            if (runningCallback != null) {
                runningCallback.run();
            }

            try {
                final CountDownLatch latch = stopLatch;
                while (latch.getCount() != 0) {
                    latch.await();
                }
            } catch (final InterruptedException ex) {
                logger.log(Level.SEVERE, ex.getLocalizedMessage(), ex);
                Thread.currentThread().interrupt();
            }
        } catch (final RemoteSecurityException e) {
            throw new EngineException("Invalid remote security configuration: " + e.getMessage());
        } finally {
            cleanup(fileName);
        }
    }

    private void cleanup(final String fileName) {
        if (backupExecutor != null) {
            backupExecutor.shutdownNow();
            backupExecutor = null;
        }
        if (messageBusServer != null && localListener != null) {
            messageBusServer.removeLocalListener(localListener);
        }
        localListener = null;
        if (serverEngine != null) {
            try {
                exportXML(serverEngine, fileName);
                EngineFactory.removeOldCompressedXML(fileName, serverEngine.getRetainedBackupLimit());
            } catch (final RuntimeException e) {
                logger.log(Level.WARNING, "Unable to export a final XML backup", e);
            }
        }
        if (messageBusServer != null) {
            messageBusServer.setShutdownHandler(null);
            messageBusServer.stopServer();
            messageBusServer = null;
        }
        serverEngine = null;
        if (em != null) {
            try {
                em.close();
            } catch (final RuntimeException e) {
                logger.log(Level.FINE, "Error closing the server EntityManager", e);
            }
            em = null;
        }
        if (factory != null) {
            try {
                factory.close();
            } catch (final RuntimeException e) {
                logger.log(Level.FINE, "Error closing the server EntityManagerFactory", e);
            }
            factory = null;
        }
        if (attachmentTransferServer != null) {
            attachmentTransferServer.stopServer();
            attachmentTransferServer = null;
        }
        if (distributedLockServer != null) {
            distributedLockServer.stopServer();
            distributedLockServer = null;
        }
        if (jdbcGateway != null) {
            jdbcGateway.stop();
            jdbcGateway = null;
        }
        if (databaseBackend != null) {
            databaseBackend.stop();
            databaseBackend = null;
        }
        runningCallback = null;
        dirty = false;
        logger.info("Secure network server stopped");
    }

    static org.h2.tools.Server startH2Server(final org.h2.server.Service service, final String[] arguments)
            throws SQLException {
        final org.h2.tools.Server server = new org.h2.tools.Server(service, arguments);
        try {
            server.start();
            return server;
        } catch (final SQLException | RuntimeException e) {
            server.stop();
            throw e;
        }
    }

    private DatabaseBackend startDatabaseBackend(final DataStoreType dataStoreType, final String fileName)
            throws EngineException {
        final Path databaseFile = Paths.get(fileName).toAbsolutePath().normalize();
        final String basePath = FileUtils.stripFileExtension(databaseFile.toString());

        switch (dataStoreType) {
            case H2_DATABASE:
            case H2MV_DATABASE:
                try {
                    final String[] arguments = {
                            "-tcpPort", "0",
                            "-tcpDaemon",
                            "-ifNotExists",
                            "-key", JpaConfiguration.UNIT_NAME, basePath
                    };
                    final org.h2.tools.Server h2Server =
                            startH2Server(new LoopbackH2TcpServer(), arguments);
                    final int backendPort = h2Server.getPort();
                    if (backendPort <= 0) {
                        h2Server.stop();
                        throw new EngineException("Unable to start the internal H2 database backend");
                    }
                    logger.log(Level.INFO, "Internal loopback H2 backend started on port: {0}", backendPort);
                    return new DatabaseBackend(backendPort, h2Server, null);
                } catch (final SQLException e) {
                    logger.log(Level.SEVERE, "Could not start the database server",
                            DiagnosticRedactor.databaseFailure(e));
                    throw new EngineException("Could not start the database server");
                }
            case HSQL_DATABASE:
                try {
                    final int backendPort = allocateLoopbackPort();
                    final org.hsqldb.server.Server hsqlServer = new org.hsqldb.server.Server();
                    hsqlServer.setAddress(LOOPBACK);
                    hsqlServer.setPort(backendPort);
                    hsqlServer.setDaemon(true);
                    hsqlServer.setNoSystemExit(true);
                    hsqlServer.setSilent(true);
                    hsqlServer.setDatabaseName(0, JpaConfiguration.UNIT_NAME);
                    hsqlServer.setDatabasePath(0, "file:" + basePath);
                    hsqlServer.start();
                    waitForHsqlOnline(hsqlServer);
                    JpaDatabasePaths.registerHsql("jdbc:hsqldb:hsql://" + LOOPBACK + ":" + backendPort
                            + "/" + JpaConfiguration.UNIT_NAME, basePath);
                    logger.log(Level.INFO,
                            "Internal loopback HSQLDB backend started on port: {0}", backendPort);
                    return new DatabaseBackend(backendPort, null, hsqlServer);
                } catch (final IOException e) {
                    logger.log(Level.SEVERE, "Could not allocate a loopback database port", e);
                    throw new EngineException("Could not allocate a loopback database port");
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new EngineException("Interrupted starting the database server");
                }
            default:
                throw new EngineException("Unsupported database type for server usage");
        }
    }

    private static int allocateLoopbackPort() throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress(InetAddress.getByName(LOOPBACK), 0), 1);
            return socket.getLocalPort();
        }
    }

    private static void waitForHsqlOnline(final org.hsqldb.server.Server hsqlServer)
            throws InterruptedException, EngineException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            final int state = hsqlServer.getState();
            if (state == org.hsqldb.server.ServerConstants.SERVER_STATE_ONLINE) {
                return;
            }
            if (state == org.hsqldb.server.ServerConstants.SERVER_STATE_SHUTDOWN) {
                break;
            }
            Thread.sleep(25L);
        }
        hsqlServer.shutdown();
        throw new EngineException("HSQLDB backend did not start");
    }

    /**
     * Stops this server and waits for the startup method to finish cleanup.
     */
    public void stopServer() {
        if (!stopping) {
            stopping = true;
            stopLatch.countDown();
        }
    }

    private Engine createEngine(final DataStoreType dataStoreType, final int backendPort,
                                final char[] password, final LockManager lockManager,
                                final AttachmentManager attachmentManager) {

        final Properties properties = JpaConfiguration.getInternalProperties(dataStoreType, backendPort, password);

        Engine engine = null;

        try {
            // An exception will be thrown if the password is not correct, or the database did not have a password
            if (SqlUtils.isConnectionValid(properties)) {
                factory = Persistence.createEntityManagerFactory(JpaConfiguration.UNIT_NAME, properties);
                em = factory.createEntityManager();

                logger.info("Created secure local JPA container and engine");

                engine = new Engine(new JpaEngineDAO(em, true), lockManager, attachmentManager,
                        SERVER_ENGINE); // treat as a remote engine
            }
        } catch (final Exception e) {
            logger.log(Level.SEVERE, "Could not open the server database", DiagnosticRedactor.databaseFailure(e));
        }

        return engine;
    }

    private static void exportXML(final Engine engine, final String fileName) {
        ArrayList<StoredObject> list = new ArrayList<>(engine.getStoredObjects());

        EngineFactory.exportCompressedXML(fileName, list);
    }

    /**
     * H2 1.4.200 binds its TCP listener to all interfaces. This subclass owns the listener
     * lifecycle so the loopback socket is bound before H2 initializes its port-keyed
     * management state and registry entry.
     */
    private static final class LoopbackH2TcpServer extends org.h2.server.TcpServer {

        private static final Field SOCKET_FIELD = h2Field("serverSocket");
        private static final Field PORT_FIELD = h2Field("port");
        private static final Field STOP_FIELD = h2Field("stop");
        private static final Field SERVERS_FIELD = h2Field("SERVERS");
        private static final Method INIT_MANAGEMENT_DB = h2Method("initManagementDb");
        private static final Method STOP_MANAGEMENT_DB = h2Method("stopManagementDb");

        private static Field h2Field(final String name) {
            try {
                final Field field = org.h2.server.TcpServer.class.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (final NoSuchFieldException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private static Method h2Method(final String name) {
            try {
                final Method method = org.h2.server.TcpServer.class.getDeclaredMethod(name);
                method.setAccessible(true);
                return method;
            } catch (final NoSuchMethodException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        @Override
        public synchronized void start() throws SQLException {
            ServerSocket loopbackSocket = null;
            try {
                final int requestedPort = PORT_FIELD.getInt(this);
                loopbackSocket = new ServerSocket();
                loopbackSocket.setReuseAddress(true);
                loopbackSocket.bind(new InetSocketAddress(InetAddress.getByName(LOOPBACK), requestedPort), 50);
                SOCKET_FIELD.set(this, loopbackSocket);
                PORT_FIELD.setInt(this, loopbackSocket.getLocalPort());
                STOP_FIELD.setBoolean(this, false);
                INIT_MANAGEMENT_DB.invoke(this);
            } catch (final Exception e) {
                if (loopbackSocket != null) {
                    try {
                        loopbackSocket.close();
                    } catch (final IOException ignored) {
                        // ignore
                    }
                }
                rollbackPartialStart();
                final Throwable cause = e instanceof InvocationTargetException invocation && invocation.getCause() != null
                        ? invocation.getCause() : e;
                throw new SQLException("Unable to bind the internal H2 backend to loopback", cause);
            }
        }

        @Override
        public synchronized boolean isRunning(final boolean traceError) {
            final ServerSocket socket;
            try {
                socket = (ServerSocket) SOCKET_FIELD.get(this);
            } catch (final IllegalAccessException e) {
                return false;
            }
            if (socket == null || socket.isClosed() || !socket.isBound()) {
                return false;
            }
            try (Socket probe = new Socket()) {
                probe.connect(new InetSocketAddress(socket.getInetAddress(), socket.getLocalPort()), 1000);
                return true;
            } catch (final IOException e) {
                return false;
            }
        }

        private void rollbackPartialStart() {
            try {
                STOP_MANAGEMENT_DB.invoke(this);
            } catch (final Exception ignored) {
                // management database was not initialized
            }
            try {
                SOCKET_FIELD.set(this, null);
            } catch (final IllegalAccessException ignored) {
                // best-effort cleanup
            }
            try {
                final int port = PORT_FIELD.getInt(this);
                final Object servers = SERVERS_FIELD.get(null);
                if (servers instanceof Map<?, ?> map) {
                    map.remove(port);
                }
            } catch (final IllegalAccessException ignored) {
                // best-effort cleanup
            }
        }
    }

    private static final class DatabaseBackend {

        private final int port;
        private final org.h2.tools.Server h2Server;
        private final org.hsqldb.server.Server hsqlServer;

        private DatabaseBackend(final int port, final org.h2.tools.Server h2Server,
                                final org.hsqldb.server.Server hsqlServer) {
            this.port = port;
            this.h2Server = h2Server;
            this.hsqlServer = hsqlServer;
        }

        private int port() {
            return port;
        }

        /**
         * Returns whether the embedded database server still has an accepted client session
         * for the gateway backend socket whose local port is {@code localPort}. Used to confirm
         * that a fenced relay's accepted database work has finished closing and rolling back.
         */
        private boolean hasActiveClientConnection(final int localPort) throws Exception {
            if (h2Server != null) {
                final Object service = h2Server.getService();
                if (!(service instanceof org.h2.server.TcpServer tcpServer)) {
                    return true;
                }
                final Field runningField = org.h2.server.TcpServer.class.getDeclaredField("running");
                runningField.setAccessible(true);
                final Object running = runningField.get(tcpServer);
                synchronized (running) {
                    for (final Object thread : (java.util.Set<?>) running) {
                        final Field transferField = thread.getClass().getDeclaredField("transfer");
                        transferField.setAccessible(true);
                        final Object transfer = transferField.get(thread);
                        final Method getSocket = transfer.getClass().getMethod("getSocket");
                        final Socket socket = (Socket) getSocket.invoke(transfer);
                        if (socket != null && socket.getPort() == localPort) {
                            return true;
                        }
                    }
                }
                return false;
            }
            if (hsqlServer != null) {
                final Field syncField = org.hsqldb.server.Server.class.getDeclaredField("serverConnSetSync");
                syncField.setAccessible(true);
                final Field setField = org.hsqldb.server.Server.class.getDeclaredField("serverConnSet");
                setField.setAccessible(true);
                final Object sync = syncField.get(hsqlServer);
                final Object connections = setField.get(hsqlServer);
                synchronized (sync) {
                    final Object[] snapshot =
                            (Object[]) connections.getClass().getMethod("toArray").invoke(connections);
                    for (final Object connection : snapshot) {
                        final Field socketField = connection.getClass().getDeclaredField("socket");
                        socketField.setAccessible(true);
                        final Socket socket = (Socket) socketField.get(connection);
                        if (socket != null && socket.getPort() == localPort) {
                            return true;
                        }
                    }
                }
                return false;
            }
            return true;
        }

        private void stop() {
            if (h2Server != null) {
                try {
                    h2Server.stop();
                } catch (final RuntimeException e) {
                    logger.log(Level.FINE, "Error stopping the H2 backend", e);
                }
            }
            if (hsqlServer != null) {
                try {
                    // Server.stop() only releases the listener socket and returns while the
                    // database is still shutting down asynchronously. Server.shutdown()
                    // releases the catalog and waits for connection threads, so database
                    // files are no longer locked when server cleanup returns.
                    hsqlServer.shutdown();
                } catch (final RuntimeException e) {
                    logger.log(Level.FINE, "Error stopping the HSQLDB backend", e);
                }
            }
        }
    }
}
