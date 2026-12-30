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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;

/**
 * Netty-backed authenticated remote session with monotonic outbound sequence numbers and a
 * bounded pending outbound byte budget.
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
    private final long maxPendingOutboundBytes;
    private final Object outboundLock = new Object();
    private long sequence = 0L;
    private long pendingOutboundBytes;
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
        this.maxPendingOutboundBytes = Math.max(limits.maxFrameBytes() * 2L, 128L * 1024L);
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
        validateOutbound(opcode, payload);
        final long reservedBytes = estimateFrameBytes(payload);
        if (!reserveOutbound(reservedBytes)) {
            throw new RemoteSecurityException("Outbound remote frame queue is full");
        }
        try {
            context.executor().execute(() -> writeFrame(opcode, payload, reservedBytes, null));
        } catch (final RejectedExecutionException e) {
            releaseOutbound(reservedBytes);
            throw new RemoteSecurityException("Remote connection is closed");
        }
    }

    @Override
    public boolean sendFlowControlled(final String opcode, final byte[] payload, final long timeoutMillis,
                                      final BooleanSupplier cancelled) throws RemoteSecurityException,
            InterruptedException {
        validateOutbound(opcode, payload);
        if (cancelled != null && cancelled.getAsBoolean()) {
            return false;
        }
        if (!context.channel().isActive()) {
            return false;
        }
        final long reservedBytes = estimateFrameBytes(payload);
        if (reservedBytes > maxPendingOutboundBytes) {
            throw new RemoteSecurityException("Remote frame exceeds the outbound queue budget");
        }
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMillis));
        synchronized (outboundLock) {
            while (pendingOutboundBytes + reservedBytes > maxPendingOutboundBytes) {
                if (!isAwaitable(cancelled)) {
                    return false;
                }
                final long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                outboundLock.wait(Math.max(1L, Math.min(100L, TimeUnit.NANOSECONDS.toMillis(remaining))));
            }
            if (!isAwaitable(cancelled)) {
                return false;
            }
            pendingOutboundBytes += reservedBytes;
        }

        final CompletableFuture<Void> written = new CompletableFuture<>();
        try {
            context.executor().execute(() -> writeFrame(opcode, payload, reservedBytes, written));
        } catch (final RejectedExecutionException e) {
            releaseOutbound(reservedBytes);
            throw new RemoteSecurityException("Remote connection is closed");
        }

        while (!written.isDone()) {
            if (!isAwaitable(cancelled)) {
                return false;
            }
            final long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            try {
                written.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100L)), TimeUnit.NANOSECONDS);
            } catch (final TimeoutException ignored) {
                // poll cancellation and deadline
            } catch (final ExecutionException e) {
                throw new RemoteSecurityException("Remote write failed", e.getCause());
            }
        }
        try {
            written.get();
            return true;
        } catch (final ExecutionException e) {
            throw new RemoteSecurityException("Remote write failed", e.getCause());
        }
    }

    private boolean isAwaitable(final BooleanSupplier cancelled) {
        return context.channel().isActive() && (cancelled == null || !cancelled.getAsBoolean());
    }

    private void validateOutbound(final String opcode, final byte[] payload) throws RemoteSecurityException {
        if (payload != null && payload.length > limits.maxMessageBytes()) {
            throw new RemoteSecurityException("Remote protocol payload exceeds the configured maximum");
        }
        if (!context.channel().isActive()) {
            throw new RemoteSecurityException("Remote connection is closed");
        }
    }

    private static long estimateFrameBytes(final byte[] payload) {
        final long payloadBytes = payload == null ? 0L : payload.length;
        return 128L + ((payloadBytes + 2L) / 3L) * 4L;
    }

    private boolean reserveOutbound(final long bytes) {
        synchronized (outboundLock) {
            if (pendingOutboundBytes + bytes > maxPendingOutboundBytes) {
                return false;
            }
            pendingOutboundBytes += bytes;
            return true;
        }
    }

    private void releaseOutbound(final long bytes) {
        synchronized (outboundLock) {
            pendingOutboundBytes = Math.max(0L, pendingOutboundBytes - bytes);
            outboundLock.notifyAll();
        }
    }

    @Override
    public long pendingOutboundBytes() {
        synchronized (outboundLock) {
            return pendingOutboundBytes;
        }
    }

    @Override
    public long maxPendingOutboundBytes() {
        return maxPendingOutboundBytes;
    }

    private void writeFrame(final String opcode, final byte[] payload, final long reservedBytes,
                            final CompletableFuture<Void> completion) {
        if (!context.channel().isActive()) {
            releaseOutbound(reservedBytes);
            if (completion != null) {
                completion.completeExceptionally(new RemoteSecurityException("Remote connection is closed"));
            }
            return;
        }
        try {
            final long nextSequence = ++sequence;
            final String line = RemoteProtocol.encodeFrame(
                    new RemoteFrame(direction, channel, sessionId, nextSequence, opcode, payload),
                    limits.maxMessageBytes());
            final ChannelFuture future = context.writeAndFlush(line + "\n");
            lastWriteNanos = System.nanoTime();
            future.addListener(result -> {
                releaseOutbound(reservedBytes);
                if (!result.isSuccess()) {
                    context.close();
                    if (completion != null) {
                        completion.completeExceptionally(new RemoteSecurityException("Remote write failed"));
                    }
                } else if (completion != null) {
                    completion.complete(null);
                }
            });
        } catch (final RemoteSecurityException | RuntimeException e) {
            releaseOutbound(reservedBytes);
            context.close();
            if (completion != null) {
                completion.completeExceptionally(e);
            }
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
