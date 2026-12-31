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
package jgnash.engine.remote;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LineBasedFrameDecoder;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.handler.ssl.SslHandler;
import jgnash.net.ConnectionFactory;

/**
 * Reusable secure client connection: TLS 1.3 mutual authentication, protocol handshake,
 * authenticated envelopes, and bounded heartbeat handling.
 */
public final class RemoteClientConnection {

    private static final Logger logger = Logger.getLogger(RemoteClientConnection.class.getName());

    private final RemoteSecurityContext security;
    private final String host;
    private final int port;
    private final RemoteChannel remoteChannel;
    private final RemoteClientDelegate delegate;
    private final Object connectLock = new Object();
    private final Object stateLock = new Object();

    private Channel channel;
    private EventLoopGroup group;
    private RemoteSession session;
    private boolean closed;
    private long attemptCounter;

    public RemoteClientConnection(final RemoteSecurityContext security, final String host, final int port,
                                  final RemoteChannel channel, final RemoteClientDelegate delegate) {
        this.security = security;
        this.host = host;
        this.port = port;
        this.remoteChannel = channel;
        this.delegate = delegate;
    }

    public boolean connect() {
        synchronized (connectLock) {
            final RemoteSession current = snapshotSession();
            if (current != null && current.isOpen()) {
                return true;
            }
            final CloseResources stale;
            final long attempt;
            synchronized (stateLock) {
                if (closed) {
                    // close() permanently retires this connection instance; a generation
                    // retired before its transport starts must never open a new transport.
                    return false;
                }
                session = null;
                stale = takeResourcesLocked();
                attempt = ++attemptCounter;
            }
            closeResourcesSync(stale);

            final EventLoopGroup attemptGroup = new NioEventLoopGroup(1);
            final boolean registered;
            synchronized (stateLock) {
                registered = !closed && attemptCounter == attempt;
                if (registered) {
                    group = attemptGroup;
                }
            }
            if (!registered) {
                shutdownGroup(attemptGroup);
                return false;
            }

            final RemoteClientSessionHandler handler =
                    new RemoteClientSessionHandler(security, remoteChannel, delegate);
            final Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(attemptGroup)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, ConnectionFactory.getConnectionTimeout() * 1000)
                    .option(ChannelOption.SO_KEEPALIVE, true)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(final SocketChannel socketChannel) {
                            final SslHandler sslHandler = new SslHandler(security.newClientEngine(host, port));
                            sslHandler.setHandshakeTimeoutMillis(security.limits().handshakeTimeoutMillis());
                            socketChannel.pipeline().addLast("ssl", sslHandler);
                            socketChannel.pipeline().addLast("framer",
                                    new LineBasedFrameDecoder(security.limits().maxFrameBytes(), true, true));
                            socketChannel.pipeline().addLast("decoder", new StringDecoder(StandardCharsets.UTF_8));
                            socketChannel.pipeline().addLast("encoder", new StringEncoder(StandardCharsets.UTF_8));
                            socketChannel.pipeline().addLast("session", handler);
                            sslHandler.handshakeFuture().addListener(future -> {
                                if (future.isSuccess()) {
                                    handler.onTlsHandshakeSuccessAsync();
                                } else {
                                    handler.onTlsHandshakeFailureAsync(future.cause());
                                }
                            });
                        }
                    });

            Channel attemptChannel = null;
            try {
                final ChannelFuture connectFuture = bootstrap.connect(host, port);
                connectFuture.await();
                attemptChannel = connectFuture.channel();
                if (!connectFuture.isSuccess()) {
                    logger.warning("Failed to connect to remote " + remoteChannel + " server");
                    discardAttempt(attemptChannel, attemptGroup, attempt);
                    return false;
                }
                final boolean tracked;
                synchronized (stateLock) {
                    tracked = !closed && attemptCounter == attempt && group == attemptGroup;
                    if (tracked) {
                        // Expose the in-progress channel so close() during a stalled handshake
                        // aborts it immediately instead of waiting for the handshake timeout.
                        channel = attemptChannel;
                    }
                }
                if (!tracked) {
                    discardAttempt(attemptChannel, attemptGroup, attempt);
                    return false;
                }
                final RemoteSession established =
                        handler.awaitSession(security.limits().handshakeTimeoutMillis() + 1000L);
                if (established == null) {
                    logger.warning("Remote " + remoteChannel + " client handshake failed");
                    discardAttempt(attemptChannel, attemptGroup, attempt);
                    return false;
                }
                final boolean published;
                synchronized (stateLock) {
                    published = !closed && attemptCounter == attempt && group == attemptGroup
                            && established.isOpen();
                    if (published) {
                        channel = attemptChannel;
                        session = established;
                    }
                }
                if (!published) {
                    discardAttempt(attemptChannel, attemptGroup, attempt);
                    return false;
                }
                logger.info("Connected securely to remote " + remoteChannel + " server");
                return true;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                discardAttempt(attemptChannel, attemptGroup, attempt);
                return false;
            } catch (final RuntimeException e) {
                logger.log(Level.WARNING, "Failed to connect to remote " + remoteChannel + " server: "
                        + e.getClass().getSimpleName());
                discardAttempt(attemptChannel, attemptGroup, attempt);
                return false;
            }
        }
    }

    private void discardAttempt(final Channel attemptChannel, final EventLoopGroup attemptGroup,
                                final long attempt) {
        synchronized (stateLock) {
            if (attemptCounter == attempt) {
                if (channel == attemptChannel) {
                    channel = null;
                }
                if (group == attemptGroup) {
                    group = null;
                }
            }
        }
        if (attemptChannel != null) {
            try {
                attemptChannel.close().syncUninterruptibly();
            } catch (final RuntimeException e) {
                logger.log(Level.FINE, "Ignoring remote channel close failure", e);
            }
        }
        shutdownGroup(attemptGroup);
    }

    public void send(final String opcode, final byte[] payload) throws RemoteSecurityException {
        final RemoteSession current = snapshotSession();
        if (current == null || !current.isOpen()) {
            throw new RemoteSecurityException("Remote " + remoteChannel + " connection is not open");
        }
        current.send(opcode, payload);
    }

    public RemoteSession.FlowWriteResult sendFlowControlled(final String opcode, final byte[] payload,
                                                           final long timeoutMillis,
                                                           final java.util.function.BooleanSupplier cancelled)
            throws RemoteSecurityException, InterruptedException {
        final RemoteSession current = snapshotSession();
        if (current == null || !current.isOpen()) {
            throw new RemoteSecurityException("Remote " + remoteChannel + " connection is not open");
        }
        return current.sendFlowControlled(opcode, payload, timeoutMillis, cancelled);
    }

    public RemoteSession getSession() {
        return snapshotSession();
    }

    public boolean isConnected() {
        final RemoteSession current = snapshotSession();
        return current != null && current.isOpen();
    }

    public void close() {
        final CloseResources resources;
        synchronized (stateLock) {
            closed = true;
            attemptCounter++;
            session = null;
            resources = takeResourcesLocked();
        }
        final Channel currentChannel = resources.channel();
        if (currentChannel != null && inGroupEventLoop(resources.group())) {
            // Never block the connection's own event loop with a synchronous close or group
            // shutdown; complete teardown from a virtual thread instead.
            closeAsync(resources);
            return;
        }
        closeResourcesSync(resources);
    }

    /**
     * Starts connection teardown without blocking the caller, including event-loop threads.
     */
    public void closeAsync() {
        final CloseResources resources;
        synchronized (stateLock) {
            closed = true;
            attemptCounter++;
            session = null;
            resources = takeResourcesLocked();
        }
        closeAsync(resources);
    }

    public boolean wasClosed() {
        synchronized (stateLock) {
            return closed;
        }
    }

    private RemoteSession snapshotSession() {
        synchronized (stateLock) {
            return session;
        }
    }

    private CloseResources takeResourcesLocked() {
        final CloseResources resources = new CloseResources(channel, group);
        channel = null;
        group = null;
        return resources;
    }

    private void closeAsync(final CloseResources resources) {
        if (resources.channel() != null) {
            resources.channel().close();
        }
        Thread.ofVirtual().name("jGnash Remote Connection Close").start(() -> {
            final Channel currentChannel = resources.channel();
            if (currentChannel != null) {
                try {
                    currentChannel.closeFuture().await(1_000L, TimeUnit.MILLISECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            shutdownGroup(resources.group());
        });
    }

    private static void closeResourcesSync(final CloseResources resources) {
        final Channel currentChannel = resources.channel();
        if (currentChannel != null) {
            try {
                currentChannel.close().syncUninterruptibly();
            } catch (final RuntimeException e) {
                logger.log(Level.FINE, "Ignoring remote channel close failure", e);
            }
        }
        shutdownGroup(resources.group());
    }

    private static void shutdownGroup(final EventLoopGroup group) {
        if (group != null) {
            try {
                group.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            } catch (final RuntimeException e) {
                logger.log(Level.FINE, "Ignoring remote event loop shutdown failure", e);
            }
        }
    }

    private static boolean inGroupEventLoop(final EventLoopGroup group) {
        return group != null && group.next().inEventLoop();
    }

    private record CloseResources(Channel channel, EventLoopGroup group) {
    }
}
