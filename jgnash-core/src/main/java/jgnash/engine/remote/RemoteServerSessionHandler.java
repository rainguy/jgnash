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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import javax.net.ssl.SSLSession;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.ssl.SslHandler;

/**
 * Server-side TLS peer authentication, protocol hello/welcome, frame validation,
 * replay protection, and heartbeat handling.
 */
final class RemoteServerSessionHandler extends SimpleChannelInboundHandler<String> {

    private static final Logger logger = Logger.getLogger(RemoteServerSessionHandler.class.getName());
    private static final byte[] EMPTY = new byte[0];

    private final RemoteSecurityContext security;
    private final RemoteChannel channel;
    private final RemotePreTlsGuard guard;
    private final RemoteServerDelegate delegate;
    private final RemoteLimits limits;

    private ChannelHandlerContext context;
    private X509Certificate peerCertificate;
    private String principal;
    private java.util.Set<RemoteCapability> capabilities;
    private boolean tlsComplete;
    private final AtomicBoolean failed = new AtomicBoolean(false);
    private boolean closedNotified;
    private NettyRemoteSession session;
    private long lastClientSequence;
    private long lastReadNanos = System.nanoTime();
    private ScheduledFuture<?> heartbeat;

    RemoteServerSessionHandler(final RemoteSecurityContext security, final RemoteChannel channel,
                               final RemotePreTlsGuard guard, final RemoteServerDelegate delegate) {
        this.security = security;
        this.channel = channel;
        this.guard = guard;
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
        super.channelActive(ctx);
    }

    void onTlsHandshakeSuccessAsync() {
        runOnEventLoop(this::processTlsSuccess);
    }

    void onTlsHandshakeFailureAsync(final Throwable cause) {
        runOnEventLoop(() -> fail(cause));
    }

    private void runOnEventLoop(final Runnable task) {
        if (context == null || failed.get()) {
            return;
        }
        if (context.executor().inEventLoop()) {
            task.run();
        } else {
            context.executor().execute(task);
        }
    }

    private void processTlsSuccess() {
        if (tlsComplete || failed.get()) {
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
            peerCertificate = RemoteTlsSupport.extractPeerCertificate(sslSession);
            RemoteTlsSupport.validatePeerCertificate(peerCertificate, true, new Date());
            final RemoteAuthorizationPolicy.Entry entry =
                    security.policy().authorize(peerCertificate, channelCapability(channel));
            principal = entry.principal();
            capabilities = entry.capabilities();
            tlsComplete = true;
        } catch (final Exception e) {
            fail(e);
        }
    }

    private static RemoteCapability channelCapability(final RemoteChannel channel) {
        return switch (channel) {
            case BUS -> RemoteCapability.BUS;
            case LOCK -> RemoteCapability.LOCK;
            case ATTACHMENT -> RemoteCapability.ATTACHMENT;
            case DATA -> RemoteCapability.DATA;
        };
    }

    @Override
    protected void channelRead0(final ChannelHandlerContext ctx, final String line) {
        if (failed.get()) {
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
                handleHello(line);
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

    private void handleHello(final String line) throws RemoteSecurityException {
        RemoteProtocol.parseHello(line, channel);
        final String sessionId = RemoteProtocol.newToken();
        final String serverNonce = RemoteProtocol.newToken();
        final String welcome = RemoteProtocol.encodeWelcome(sessionId, serverNonce);
        context.writeAndFlush(welcome + "\n");
        session = new NettyRemoteSession(context, channel, sessionId, 'S', principal, capabilities,
                peerCertificate, security.policy(), limits, this::failProtocol, this::failOverload);
        guard.markAuthenticated();
        startHeartbeat();
        try {
            delegate.onSessionEstablished(session);
        } catch (final Exception e) {
            fail(e);
        }
    }

    private void validateFrame(final RemoteFrame frame) throws RemoteSecurityException {
        if (frame.direction() != 'C') {
            throw new RemoteSecurityException("Invalid client frame direction");
        }
        if (frame.channel() != channel) {
            throw new RemoteSecurityException("Remote frame channel mismatch");
        }
        if (!session.getSessionId().equals(frame.sessionId())) {
            throw new RemoteSecurityException("Remote frame session mismatch");
        }
        if (frame.sequence() <= lastClientSequence) {
            throw new RemoteSecurityException("Replayed or out-of-order remote frame rejected");
        }
        lastClientSequence = frame.sequence();
        if (!RemoteOpcodes.clientOpcodes(channel).contains(frame.opcode())) {
            throw new RemoteSecurityException("Remote opcode is not allowed from a client");
        }
    }

    private void startHeartbeat() {
        final long interval = limits.heartbeatIntervalMillis();
        heartbeat = context.executor().scheduleAtFixedRate(() -> {
            if (failed.get() || session == null) {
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

    private void failOverload(final String reason) {
        closeForFailure(new RemoteSecurityException(reason), false);
    }

    private void fail(final Throwable cause) {
        closeForFailure(cause, true);
    }

    private void closeForFailure(final Throwable cause, final boolean recordAuthFailure) {
        if (!failed.compareAndSet(false, true)) {
            return;
        }
        if (heartbeat != null) {
            heartbeat.cancel(false);
        }
        if (recordAuthFailure) {
            guard.recordFailure();
            logger.warning("Remote " + channel + " connection failed security/protocol validation: "
                    + cause.getClass().getSimpleName());
        } else {
            logger.info("Remote " + channel + " connection closed due to overload: " + cause.getMessage());
        }
        if (context != null) {
            context.close();
        }
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        if (heartbeat != null) {
            heartbeat.cancel(false);
        }
        if (session != null && !closedNotified) {
            closedNotified = true;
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
        if (!failed.get() && session == null) {
            fail(cause);
        } else if (!failed.get()) {
            logger.warning("Remote " + channel + " connection I/O error: " + cause.getClass().getSimpleName());
            ctx.close();
        }
    }
}
