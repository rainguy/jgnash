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

import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;
import javax.net.ssl.SSLSession;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.ssl.SslHandler;

/**
 * Client-side TLS server certificate validation, protocol hello/welcome, frame validation,
 * replay protection, and heartbeat handling.
 */
final class RemoteClientSessionHandler extends SimpleChannelInboundHandler<String> {

    private static final Logger logger = Logger.getLogger(RemoteClientSessionHandler.class.getName());
    private static final byte[] EMPTY = new byte[0];

    private final RemoteSecurityContext security;
    private final RemoteChannel channel;
    private final RemoteClientDelegate delegate;
    private final RemoteLimits limits;
    private final CompletableFuture<RemoteSession> ready = new CompletableFuture<>();

    private ChannelHandlerContext context;
    private X509Certificate serverCertificate;
    private boolean tlsComplete;
    private boolean failed;
    private NettyRemoteSession session;
    private long lastServerSequence;
    private long lastReadNanos = System.nanoTime();
    private ScheduledFuture<?> heartbeat;
    private ScheduledFuture<?> handshakeTimer;

    RemoteClientSessionHandler(final RemoteSecurityContext security, final RemoteChannel channel,
                               final RemoteClientDelegate delegate) {
        this.security = security;
        this.channel = channel;
        this.delegate = delegate;
        this.limits = security.limits();
    }

    @Override
    public void handlerAdded(final ChannelHandlerContext ctx) {
        this.context = ctx;
    }

    @Override
    public void channelActive(final ChannelHandlerContext ctx) throws Exception {
        this.context = ctx;
        this.lastReadNanos = System.nanoTime();
        handshakeTimer = ctx.executor().schedule(
                () -> fail(new RemoteSecurityException("Remote client handshake timeout")),
                limits.handshakeTimeoutMillis(), TimeUnit.MILLISECONDS);
        super.channelActive(ctx);
    }

    void onTlsHandshakeSuccessAsync() {
        runOnEventLoop(this::processTlsSuccess);
    }

    void onTlsHandshakeFailureAsync(final Throwable cause) {
        runOnEventLoop(() -> fail(cause));
    }

    private void runOnEventLoop(final Runnable task) {
        if (context == null || failed) {
            return;
        }
        if (context.executor().inEventLoop()) {
            task.run();
        } else {
            context.executor().execute(task);
        }
    }

    private void processTlsSuccess() {
        if (tlsComplete || failed) {
            return;
        }
        try {
            final SslHandler sslHandler = context.pipeline().get(SslHandler.class);
            if (sslHandler == null || !sslHandler.handshakeFuture().isSuccess()) {
                throw new RemoteSecurityException("TLS handshake is not complete");
            }
            final SSLSession sslSession = sslHandler.engine().getSession();
            if (!RemoteTlsSupport.TLS_PROTOCOL.equals(sslSession.getProtocol())) {
                throw new RemoteSecurityException("TLS 1.3 is required for remote connections");
            }
            serverCertificate = RemoteTlsSupport.extractPeerCertificate(sslSession);
            RemoteTlsSupport.validatePeerCertificate(serverCertificate, false, new Date());
            tlsComplete = true;
            final String nonce = RemoteProtocol.newToken();
            context.writeAndFlush(RemoteProtocol.encodeHello(channel, nonce) + "\n");
        } catch (final Exception e) {
            fail(e);
        }
    }

    RemoteSession awaitSession(final long timeoutMillis) {
        try {
            return ready.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (final ExecutionException | TimeoutException e) {
            return null;
        }
    }

    @Override
    protected void channelRead0(final ChannelHandlerContext ctx, final String line) {
        if (failed) {
            return;
        }
        lastReadNanos = System.nanoTime();
        if (!tlsComplete) {
            final SslHandler sslHandler = ctx.pipeline().get(SslHandler.class);
            if (sslHandler != null && sslHandler.handshakeFuture().isSuccess()) {
                processTlsSuccess();
            }
            if (!tlsComplete) {
                fail(new RemoteSecurityException("Protocol data received before TLS handshake completed"));
                return;
            }
        }
        try {
            if (session == null) {
                handleWelcome(line);
                return;
            }
            final RemoteFrame frame = RemoteProtocol.decodeFrame(line, limits.maxFrameBytes(), limits.maxMessageBytes());
            validateFrame(frame);
            if (RemoteOpcodes.PING.equals(frame.opcode())) {
                session.send(RemoteOpcodes.PONG, EMPTY);
                return;
            }
            if (RemoteOpcodes.PONG.equals(frame.opcode())) {
                return;
            }
            delegate.onFrame(session, frame);
        } catch (final RemoteSecurityException e) {
            fail(e);
        } catch (final RuntimeException e) {
            fail(e);
        }
    }

    private void handleWelcome(final String line) throws RemoteSecurityException {
        final RemoteProtocol.Welcome welcome = RemoteProtocol.parseWelcome(line);
        final String sessionId = welcome.sessionId();
        session = new NettyRemoteSession(context, channel, sessionId, 'C', "server", java.util.Collections.emptySet(),
                serverCertificate, null, limits, this::failProtocol);
        if (handshakeTimer != null) {
            handshakeTimer.cancel(false);
        }
        startHeartbeat();
        ready.complete(session);
        delegate.onConnected(session);
    }

    private void validateFrame(final RemoteFrame frame) throws RemoteSecurityException {
        if (frame.direction() != 'S') {
            throw new RemoteSecurityException("Invalid server frame direction");
        }
        if (frame.channel() != channel) {
            throw new RemoteSecurityException("Remote frame channel mismatch");
        }
        if (!session.getSessionId().equals(frame.sessionId())) {
            throw new RemoteSecurityException("Remote frame session mismatch");
        }
        if (frame.sequence() <= lastServerSequence) {
            throw new RemoteSecurityException("Replayed or out-of-order remote frame rejected");
        }
        lastServerSequence = frame.sequence();
        if (!RemoteOpcodes.serverOpcodes(channel).contains(frame.opcode())) {
            throw new RemoteSecurityException("Remote opcode is not allowed from a server");
        }
    }

    private void startHeartbeat() {
        final long interval = limits.heartbeatIntervalMillis();
        heartbeat = context.executor().scheduleAtFixedRate(() -> {
            if (failed || session == null) {
                return;
            }
            final long now = System.nanoTime();
            if (TimeUnit.NANOSECONDS.toMillis(now - lastReadNanos) > limits.heartbeatTimeoutMillis()) {
                fail(new RemoteSecurityException("Remote connection heartbeat timeout"));
                return;
            }
            if (now - session.lastWriteNanos() >= TimeUnit.MILLISECONDS.toNanos(interval)) {
                try {
                    session.send(RemoteOpcodes.PING, EMPTY);
                } catch (final RemoteSecurityException e) {
                    fail(e);
                }
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
    }

    private void failProtocol(final String reason) {
        fail(new RemoteSecurityException(reason));
    }

    private void fail(final Throwable cause) {
        if (failed) {
            return;
        }
        failed = true;
        if (handshakeTimer != null) {
            handshakeTimer.cancel(false);
        }
        if (heartbeat != null) {
            heartbeat.cancel(false);
        }
        if (!ready.isDone()) {
            ready.completeExceptionally(new RemoteSecurityException("Remote connection handshake failed", cause));
        }
        logger.warning("Remote " + channel + " client connection failed: " + cause.getClass().getSimpleName());
        if (context != null) {
            context.close();
        }
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        if (handshakeTimer != null) {
            handshakeTimer.cancel(false);
        }
        if (heartbeat != null) {
            heartbeat.cancel(false);
        }
        if (!ready.isDone()) {
            ready.completeExceptionally(new RemoteSecurityException("Remote connection closed during handshake"));
        }
        if (session != null) {
            try {
                delegate.onClosed(session);
            } catch (final RuntimeException e) {
                logger.warning("Remote " + channel + " close handler failed: " + e.getClass().getSimpleName());
            }
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        if (!failed) {
            fail(cause);
        }
    }
}
