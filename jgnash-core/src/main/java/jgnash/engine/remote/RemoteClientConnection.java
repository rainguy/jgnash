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
import java.util.concurrent.atomic.AtomicReference;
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
    private final RemoteChannel channel;
    private final RemoteClientDelegate delegate;
    private final Object connectLock = new Object();
    private final AtomicReference<EventLoopGroup> groupRef = new AtomicReference<>();
    private final AtomicReference<Channel> channelRef = new AtomicReference<>();

    private volatile RemoteSession session;
    private volatile boolean closed;

    public RemoteClientConnection(final RemoteSecurityContext security, final String host, final int port,
                                  final RemoteChannel channel, final RemoteClientDelegate delegate) {
        this.security = security;
        this.host = host;
        this.port = port;
        this.channel = channel;
        this.delegate = delegate;
    }

    public boolean connect() {
        synchronized (connectLock) {
            final RemoteSession current = session;
            if (current != null && current.isOpen()) {
                return true;
            }
            closeResourcesSync(takeResources());
            closed = false;
            final EventLoopGroup group = new NioEventLoopGroup(1);
            final RemoteClientSessionHandler handler =
                    new RemoteClientSessionHandler(security, channel, delegate);
            groupRef.set(group);

            final Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(group)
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

            try {
                final ChannelFuture connectFuture = bootstrap.connect(host, port);
                connectFuture.await();
                if (!connectFuture.isSuccess()) {
                    logger.warning("Failed to connect to remote " + channel + " server");
                    closeResourcesSync(takeResources());
                    return false;
                }
                channelRef.set(connectFuture.channel());
                final RemoteSession established =
                        handler.awaitSession(security.limits().handshakeTimeoutMillis() + 1000L);
                if (established == null) {
                    logger.warning("Remote " + channel + " client handshake failed");
                    closeResourcesSync(takeResources());
                    return false;
                }
                if (closed) {
                    closeResourcesSync(takeResources());
                    return false;
                }
                session = established;
                logger.info("Connected securely to remote " + channel + " server");
                return true;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                closeResourcesSync(takeResources());
                return false;
            } catch (final RuntimeException e) {
                logger.log(Level.WARNING, "Failed to connect to remote " + channel + " server: "
                        + e.getClass().getSimpleName());
                closeResourcesSync(takeResources());
                return false;
            }
        }
    }

    public void send(final String opcode, final byte[] payload) throws RemoteSecurityException {
        final RemoteSession current = session;
        if (current == null || !current.isOpen()) {
            throw new RemoteSecurityException("Remote " + channel + " connection is not open");
        }
        current.send(opcode, payload);
    }

    public RemoteSession.FlowWriteResult sendFlowControlled(final String opcode, final byte[] payload,
                                                           final long timeoutMillis,
                                                           final java.util.function.BooleanSupplier cancelled)
            throws RemoteSecurityException, InterruptedException {
        final RemoteSession current = session;
        if (current == null || !current.isOpen()) {
            throw new RemoteSecurityException("Remote " + channel + " connection is not open");
        }
        return current.sendFlowControlled(opcode, payload, timeoutMillis, cancelled);
    }

    public RemoteSession getSession() {
        return session;
    }

    public boolean isConnected() {
        return session != null && session.isOpen();
    }

    public void close() {
        closed = true;
        session = null;
        final CloseResources resources = takeResources();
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
        closed = true;
        session = null;
        closeAsync(takeResources());
    }

    public boolean wasClosed() {
        return closed;
    }

    private CloseResources takeResources() {
        return new CloseResources(channelRef.getAndSet(null), groupRef.getAndSet(null));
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
