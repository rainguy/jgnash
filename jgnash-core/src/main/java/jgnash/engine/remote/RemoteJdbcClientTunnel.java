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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.net.ssl.SSLSocket;
import jgnash.net.ConnectionFactory;

/**
 * Loopback-only local JDBC tunnel. Every local connection dials the remote TLS 1.3
 * mutual-auth JDBC gateway with the configured client identity.
 */
public final class RemoteJdbcClientTunnel {

    private static final Logger logger = Logger.getLogger(RemoteJdbcClientTunnel.class.getName());
    private static final String LOOPBACK = "127.0.0.1";

    private final String gatewayHost;
    private final int gatewayPort;
    private final RemoteSecurityContext security;
    private final RemoteLimits limits;
    private final Set<Socket> activeLocalSockets = new HashSet<>();
    private final Set<Socket> activeRemoteSockets = new HashSet<>();

    @FunctionalInterface
    interface AcceptorTeardownGate {
        void await() throws InterruptedException;
    }

    @FunctionalInterface
    interface CloseCapturedHook {
        void run();
    }

    private final Object lifecycleLock = new Object();
    private final AcceptorTeardownGate acceptorTeardownGate;
    private final CloseCapturedHook closeCapturedHook;
    private ServerSocket serverSocket;
    private Thread acceptorThread;
    private volatile boolean closed;
    private long generation;
    private int localPort;
    private InetAddress boundAddress;

    public RemoteJdbcClientTunnel(final String gatewayHost, final int gatewayPort,
                                  final RemoteSecurityContext security) {
        this(gatewayHost, gatewayPort, security, () -> {
        }, () -> {
        });
    }

    RemoteJdbcClientTunnel(final String gatewayHost, final int gatewayPort,
                           final RemoteSecurityContext security,
                           final AcceptorTeardownGate acceptorTeardownGate) {
        this(gatewayHost, gatewayPort, security, acceptorTeardownGate, () -> {
        });
    }

    RemoteJdbcClientTunnel(final String gatewayHost, final int gatewayPort,
                           final RemoteSecurityContext security,
                           final AcceptorTeardownGate acceptorTeardownGate,
                           final CloseCapturedHook closeCapturedHook) {
        this.gatewayHost = gatewayHost;
        this.gatewayPort = gatewayPort;
        this.security = security;
        this.limits = security.limits();
        this.acceptorTeardownGate = acceptorTeardownGate;
        this.closeCapturedHook = closeCapturedHook;
    }

    public void start() throws IOException {
        synchronized (lifecycleLock) {
            final ServerSocket socket;
            synchronized (this) {
                if (serverSocket != null) {
                    return;
                }
                final InetAddress loopback = InetAddress.getByName(LOOPBACK);
                socket = new ServerSocket();
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(loopback, 0), 50);
                serverSocket = socket;
                localPort = socket.getLocalPort();
                boundAddress = loopback;
                closed = false;
                generation++;
            }
            acceptorThread = Thread.ofPlatform().daemon()
                    .name("jGnash JDBC Tunnel Acceptor").start(() -> acceptLoop(socket));
        }
    }

    public int getLocalPort() {
        return localPort;
    }

    public InetAddress getBindAddress() {
        return boundAddress;
    }

    private void acceptLoop(final ServerSocket listener) {
        try {
            while (!closed) {
                final Socket localSocket;
                try {
                    localSocket = listener.accept();
                } catch (final SocketException e) {
                    break;
                } catch (final IOException e) {
                    if (!closed) {
                        logger.log(Level.FINE, "JDBC tunnel accept failed", e);
                    }
                    break;
                }
                if (!registerLocal(localSocket)) {
                    closeQuietly(localSocket);
                    continue;
                }
                Thread.ofVirtual().name("jGnash JDBC Tunnel Connection").start(() -> handle(localSocket));
            }
        } finally {
            try {
                acceptorTeardownGate.await();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // Close the captured listener on every exit path, including an unexpected accept
            // failure, so its bound port cannot keep accepting after the acceptor exits.
            closeQuietly(listener);
        }
    }

    ServerSocket activeListenerForTest() {
        synchronized (this) {
            return serverSocket;
        }
    }

    private synchronized boolean registerLocal(final Socket socket) {
        final int maxLocalConnections = Math.min(limits.maxConnectionsPerChannel(), limits.maxConnectionsPerIp());
        if (closed || activeLocalSockets.size() >= maxLocalConnections) {
            return false;
        }
        activeLocalSockets.add(socket);
        return true;
    }

    private synchronized void unregisterLocal(final Socket socket) {
        activeLocalSockets.remove(socket);
    }

    private synchronized void registerRemote(final Socket socket) {
        if (closed) {
            closeQuietly(socket);
        } else {
            activeRemoteSockets.add(socket);
        }
    }

    private synchronized void unregisterRemote(final Socket socket) {
        activeRemoteSockets.remove(socket);
    }

    private void handle(final Socket localSocket) {
        SSLSocket remoteSocket = null;
        try {
            localSocket.setTcpNoDelay(true);
            localSocket.setKeepAlive(true);
            remoteSocket = RemoteTlsSupport.openClientSocket(security.sslContext(), gatewayHost, gatewayPort,
                    ConnectionFactory.getConnectionTimeout() * 1000, limits.handshakeTimeoutMillis());
            remoteSocket.setSoTimeout(0);
            registerRemote(remoteSocket);
            final SSLSocket secureSocket = remoteSocket;
            final CountDownLatch relayDone = new CountDownLatch(2);
            Thread.ofVirtual().name("jGnash JDBC Tunnel Up").start(() ->
                    relay(localSocket, secureSocket, relayDone));
            Thread.ofVirtual().name("jGnash JDBC Tunnel Down").start(() ->
                    relay(secureSocket, localSocket, relayDone));
            relayDone.await();
        } catch (final Exception e) {
            if (!closed) {
                logger.log(Level.FINE, "JDBC tunnel connection failed: " + e.getClass().getSimpleName());
            }
            closeQuietly(remoteSocket);
            closeQuietly(localSocket);
        } finally {
            unregisterLocal(localSocket);
            if (remoteSocket != null) {
                unregisterRemote(remoteSocket);
            }
        }
    }

    private static void relay(final Socket source, final Socket target, final CountDownLatch done) {
        try {
            final InputStream inputStream = source.getInputStream();
            final OutputStream outputStream = target.getOutputStream();
            final byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = inputStream.read(buffer)) >= 0) {
                if (read > 0) {
                    outputStream.write(buffer, 0, read);
                    outputStream.flush();
                }
            }
        } catch (final IOException ignored) {
            // connection closed
        } finally {
            closeQuietly(source);
            closeQuietly(target);
            done.countDown();
        }
    }

    public void close() {
        final long targetGeneration;
        synchronized (this) {
            targetGeneration = generation;
        }
        closeCapturedHook.run();
        synchronized (lifecycleLock) {
            final List<Socket> sockets;
            final Thread acceptor;
            synchronized (this) {
                if (closed || generation != targetGeneration) {
                    return;
                }
                closed = true;
                sockets = new ArrayList<>(activeLocalSockets);
                sockets.addAll(activeRemoteSockets);
                activeLocalSockets.clear();
                activeRemoteSockets.clear();
                acceptor = acceptorThread;
                acceptorThread = null;
                if (serverSocket != null) {
                    closeQuietly(serverSocket);
                    serverSocket = null;
                }
            }
            for (final Socket socket : sockets) {
                closeQuietly(socket);
            }
            if (acceptor != null && acceptor != Thread.currentThread()) {
                // Wait until the acceptor has observed closure and released the listener. Do not
                // let interruption or a timeout return while the old port may still accept;
                // concurrent close callers serialize on lifecycleLock and only return after the
                // first closer has completed the teardown.
                boolean interrupted = false;
                while (acceptor.isAlive()) {
                    try {
                        acceptor.join();
                    } catch (final InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static void closeQuietly(final java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (final IOException ignored) {
                // ignore
            }
        }
    }
}
