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
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import io.netty.channel.ChannelHandlerContext;

/**
 * Netty-backed authenticated remote session with monotonic outbound sequence numbers.
 */
final class NettyRemoteSession implements RemoteSession {

    private final ChannelHandlerContext context;
    private final RemoteChannel channel;
    private final String sessionId;
    private final char direction;
    private final String principal;
    private final Set<RemoteCapability> capabilities;
    private final X509Certificate peerCertificate;
    private final RemoteAuthorizationPolicy policy;
    private final RemoteLimits limits;
    private final Consumer<String> protocolFailureHandler;
    private long sequence = 0L;
    private volatile long lastWriteNanos = System.nanoTime();

    NettyRemoteSession(final ChannelHandlerContext context, final RemoteChannel channel, final String sessionId,
                       final char direction, final String principal, final Set<RemoteCapability> capabilities,
                       final X509Certificate peerCertificate, final RemoteAuthorizationPolicy policy,
                       final RemoteLimits limits, final Consumer<String> protocolFailureHandler) {
        this.context = context;
        this.channel = channel;
        this.sessionId = sessionId;
        this.direction = direction;
        this.principal = principal;
        this.capabilities = capabilities == null || capabilities.isEmpty() ? Collections.emptySet()
                : Collections.unmodifiableSet(java.util.EnumSet.copyOf(capabilities));
        this.peerCertificate = peerCertificate;
        this.policy = policy;
        this.limits = limits;
        this.protocolFailureHandler = protocolFailureHandler;
    }

    @Override
    public String getSessionId() {
        return sessionId;
    }

    @Override
    public String getPrincipal() {
        return principal;
    }

    @Override
    public Set<RemoteCapability> getCapabilities() {
        return capabilities;
    }

    @Override
    public X509Certificate getPeerCertificate() {
        return peerCertificate;
    }

    @Override
    public RemoteChannel getChannel() {
        return channel;
    }

    @Override
    public String getRemoteAddress() {
        return String.valueOf(context.channel().remoteAddress());
    }

    @Override
    public boolean isOpen() {
        return context.channel().isActive();
    }

    @Override
    public void send(final String opcode, final byte[] payload) throws RemoteSecurityException {
        if (payload != null && payload.length > limits.maxMessageBytes()) {
            throw new RemoteSecurityException("Remote protocol payload exceeds the configured maximum");
        }
        if (!context.channel().isActive()) {
            throw new RemoteSecurityException("Remote connection is closed");
        }
        try {
            context.executor().execute(() -> writeFrame(opcode, payload));
        } catch (final RejectedExecutionException e) {
            throw new RemoteSecurityException("Remote connection is closed");
        }
    }

    private void writeFrame(final String opcode, final byte[] payload) {
        if (!context.channel().isActive()) {
            return;
        }
        try {
            final long nextSequence = ++sequence;
            final String line = RemoteProtocol.encodeFrame(
                    new RemoteFrame(direction, channel, sessionId, nextSequence, opcode, payload),
                    limits.maxMessageBytes());
            context.writeAndFlush(line + "\n").addListener(future -> {
                if (!future.isSuccess()) {
                    context.close();
                }
            });
            lastWriteNanos = System.nanoTime();
        } catch (final RemoteSecurityException e) {
            context.close();
        }
    }

    @Override
    public void setReadsPaused(final boolean paused) {
        if (!context.channel().isActive()) {
            return;
        }
        try {
            context.executor().execute(() -> {
                if (context.channel().isActive() && context.channel().config().isAutoRead() == paused) {
                    context.channel().config().setAutoRead(!paused);
                }
            });
        } catch (final RejectedExecutionException ignored) {
            // connection is closing
        }
    }

    @Override
    public void requireCapability(final RemoteCapability capability) throws RemoteSecurityException {
        if (capability == null) {
            throw new RemoteSecurityException("Required capability is missing");
        }
        if (policy != null) {
            policy.authorize(peerCertificate, capability);
        } else if (!capabilities.contains(capability)) {
            throw new RemoteSecurityException("Session lacks capability " + capability);
        }
    }

    @Override
    public void failProtocol(final String reason) {
        protocolFailureHandler.accept(reason);
    }

    @Override
    public void close() {
        context.close();
    }

    long lastWriteNanos() {
        return lastWriteNanos;
    }
}
