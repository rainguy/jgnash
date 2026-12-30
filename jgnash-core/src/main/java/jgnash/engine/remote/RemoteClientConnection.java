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
    private final RemoteChannel channel;
    private final RemoteClientDelegate delegate;

    private EventLoopGroup group;
    private Channel channelObject;
    private RemoteClientSessionHandler handler;
    private RemoteSession session;
    private boolean closed;

    public RemoteClientConnection(final RemoteSecurityContext security, final String host, final int port,
                                  final RemoteChannel channel, final RemoteClientDelegate delegate) {
        this.security = security;
        this.host = host;
        this.port = port;
        this.channel = channel;
        this.delegate = delegate;
    }

    public synchronized boolean connect() {
        if (session != null && session.isOpen()) {
            return true;
        }
        closed = false;
        group = new NioEventLoopGroup(1);
        handler = new RemoteClientSessionHandler(security, channel, delegate);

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
                closeInternal();
                return false;
            }
            channelObject = connectFuture.channel();
            session = handler.awaitSession(security.limits().handshakeTimeoutMillis() + 1000L);
            if (session == null) {
                logger.warning("Remote " + channel + " client handshake failed");
                closeInternal();
                return false;
            }
            logger.info("Connected securely to remote " + channel + " server");
            return true;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            closeInternal();
            return false;
        } catch (final RuntimeException e) {
            logger.log(Level.WARNING, "Failed to connect to remote " + channel + " server: "
                    + e.getClass().getSimpleName());
            closeInternal();
            return false;
        }
    }

    public void send(final String opcode, final byte[] payload) throws RemoteSecurityException {
        final RemoteSession current = session;
        if (current == null || !current.isOpen()) {
            throw new RemoteSecurityException("Remote " + channel + " connection is not open");
        }
        current.send(opcode, payload);
    }

    public boolean sendFlowControlled(final String opcode, final byte[] payload, final long timeoutMillis,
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

    public synchronized void close() {
        closeInternal();
    }

    private void closeInternal() {
        closed = true;
        final Channel currentChannel = channelObject;
        if (currentChannel != null) {
            currentChannel.close().syncUninterruptibly();
        }
        final EventLoopGroup currentGroup = group;
        if (currentGroup != null) {
            currentGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
        channelObject = null;
        group = null;
        session = null;
    }

    public boolean wasClosed() {
        return closed;
    }
}
