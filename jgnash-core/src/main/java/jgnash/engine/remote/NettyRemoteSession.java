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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;

/**
 * Netty-backed authenticated remote session with monotonic outbound sequence numbers and a
 * bounded pending outbound byte budget.
 */
final class NettyRemoteSession implements RemoteSession {

    private static final int WRITE_QUEUED = 0;
    private static final int WRITE_SUBMITTED = 1;
    private static final int WRITE_CANCELLED = 2;
    private static final long TRANSPORT_CLOSE_TIMEOUT_MILLIS = 1_000L;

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
    private final Consumer<String> overloadFailureHandler;
    private final long maxPendingOutboundBytes;
    private final Object outboundLock = new Object();
    private long sequence = 0L;
    private long pendingOutboundBytes;
    private volatile long lastWriteNanos = System.nanoTime();

    NettyRemoteSession(final ChannelHandlerContext context, final RemoteChannel channel, final String sessionId,
                       final char direction, final String principal, final Set<RemoteCapability> capabilities,
                       final X509Certificate peerCertificate, final RemoteAuthorizationPolicy policy,
                       final RemoteLimits limits, final Consumer<String> protocolFailureHandler) {
        this(context, channel, sessionId, direction, principal, capabilities, peerCertificate, policy, limits,
                protocolFailureHandler, protocolFailureHandler);
    }

    NettyRemoteSession(final ChannelHandlerContext context, final RemoteChannel channel, final String sessionId,
                       final char direction, final String principal, final Set<RemoteCapability> capabilities,
                       final X509Certificate peerCertificate, final RemoteAuthorizationPolicy policy,
                       final RemoteLimits limits, final Consumer<String> protocolFailureHandler,
                       final Consumer<String> overloadFailureHandler) {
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
        this.overloadFailureHandler = overloadFailureHandler == null
                ? protocolFailureHandler : overloadFailureHandler;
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
        final Runnable release = () -> releaseOutbound(reservedBytes);
        try {
            context.executor().execute(() -> writeFrame(opcode, payload, release, null));
        } catch (final RejectedExecutionException e) {
            release.run();
            throw new RemoteSecurityException("Remote connection is closed");
        }
    }

    @Override
    public FlowWriteResult sendFlowControlled(final String opcode, final byte[] payload, final long timeoutMillis,
                                              final BooleanSupplier cancelled) throws RemoteSecurityException,
            InterruptedException {
        validateOutbound(opcode, payload);
        if (cancelled != null && cancelled.getAsBoolean()) {
            return FlowWriteResult.ABORTED;
        }
        if (!context.channel().isActive()) {
            return FlowWriteResult.ABORTED;
        }
        final long reservedBytes = estimateFrameBytes(payload);
        if (reservedBytes > maxPendingOutboundBytes) {
            throw new RemoteSecurityException("Remote frame exceeds the outbound queue budget");
        }
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMillis));
        synchronized (outboundLock) {
            while (pendingOutboundBytes + reservedBytes > maxPendingOutboundBytes) {
                if (!isAwaitable(cancelled)) {
                    return FlowWriteResult.ABORTED;
                }
                final long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    return FlowWriteResult.ABORTED;
                }
                outboundLock.wait(Math.max(1L, Math.min(100L, TimeUnit.NANOSECONDS.toMillis(remaining))));
            }
            if (!isAwaitable(cancelled)) {
                return FlowWriteResult.ABORTED;
            }
            pendingOutboundBytes += reservedBytes;
        }

        final CompletableFuture<Void> written = new CompletableFuture<>();
        final AtomicBoolean released = new AtomicBoolean(false);
        final Runnable releaseOnce = () -> {
            if (released.compareAndSet(false, true)) {
                releaseOutbound(reservedBytes);
            }
        };
        // Tie the reservation to confirmed terminal channel teardown. A write promise that is
        // never completed (for example a stalled event loop or a dropped outbound promise)
        // must not retain its reservation after the transport has actually closed. The
        // listener is removed as soon as the write settles so long-lived connections do not
        // accumulate one close listener per frame.
        final ChannelFuture closeFuture = context.channel().closeFuture();
        final io.netty.channel.ChannelFutureListener closeListener = ignored -> {
            releaseOnce.run();
            if (!written.isDone()) {
                written.completeExceptionally(new WriteCancelledException());
            }
        };
        closeFuture.addListener(closeListener);
        written.whenComplete((ignored, error) -> {
            if (!closeFuture.isDone()) {
                closeFuture.removeListener(closeListener);
            }
        });
        final AtomicInteger writeState = new AtomicInteger(WRITE_QUEUED);
        try {
            context.executor().execute(() -> {
                if (!writeState.compareAndSet(WRITE_QUEUED, WRITE_SUBMITTED)) {
                    releaseOnce.run();
                    written.completeExceptionally(new WriteCancelledException());
                    return;
                }
                writeFrame(opcode, payload, releaseOnce, written);
            });
        } catch (final RejectedExecutionException e) {
            releaseOnce.run();
            throw new RemoteSecurityException("Remote connection is closed");
        }

        while (!written.isDone()) {
            if (!isAwaitable(cancelled)) {
                return cancelOrAwaitSubmitted(writeState, written, releaseOnce);
            }
            final long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                return cancelOrAwaitSubmitted(writeState, written, releaseOnce);
            }
            try {
                written.get(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100L)), TimeUnit.NANOSECONDS);
            } catch (final TimeoutException ignored) {
                // poll cancellation and deadline
            } catch (final InterruptedException e) {
                // Interruption must not abandon an in-flight frame: settle it through the same
                // terminal transport decision, then preserve the interrupt for the caller.
                final FlowWriteResult result = cancelOrAwaitSubmitted(writeState, written, releaseOnce);
                Thread.currentThread().interrupt();
                return result;
            } catch (final ExecutionException e) {
                if (e.getCause() instanceof WriteCancelledException) {
                    return FlowWriteResult.ABORTED;
                }
                throw new RemoteSecurityException("Remote write failed", e.getCause());
            }
        }
        try {
            written.get();
            return FlowWriteResult.COMMITTED;
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof WriteCancelledException) {
                return FlowWriteResult.ABORTED;
            }
            throw new RemoteSecurityException("Remote write failed", e.getCause());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return written.isDone() && !written.isCompletedExceptionally()
                    ? FlowWriteResult.COMMITTED : FlowWriteResult.ABORTED;
        }
    }

    private FlowWriteResult cancelOrAwaitSubmitted(final AtomicInteger writeState,
                                                   final CompletableFuture<Void> written,
                                                   final Runnable releaseOnce) {
        if (writeState.compareAndSet(WRITE_QUEUED, WRITE_CANCELLED)) {
            releaseOnce.run();
            written.completeExceptionally(new WriteCancelledException());
            return FlowWriteResult.ABORTED;
        }
        // The frame has already been handed to the event loop and may reach the transport even
        // after close is requested (for example a graceful TLS close flushing buffered bytes).
        // Request close and then wait for one terminal transport decision: either the actual write
        // future settles (success -> committed, failure -> aborted), or the transport is fully
        // closed while the write promise is still unresolved (it can no longer be delivered).
        // If graceful close does not settle the transport, escalate to a normal Netty close
        // initiated directly on the event loop. Only classify the write as aborted after confirmed
        // failure, cancellation before submission, or confirmed transport closure; if the bounded
        // wait expires while the transport is still active and the write unresolved, report
        // INDETERMINATE rather than claiming an abort.
        final ChannelFuture closeFuture = context.close();
        final long closeDeadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(TRANSPORT_CLOSE_TIMEOUT_MILLIS);
        final long terminalCloseDeadlineNanos = closeDeadlineNanos
                + TimeUnit.MILLISECONDS.toNanos(TRANSPORT_CLOSE_TIMEOUT_MILLIS);
        boolean interrupted = false;
        boolean terminalCloseRequested = false;
        try {
            while (true) {
                if (written.isDone()) {
                    return resolveWritten(written);
                }
                if (!context.channel().isActive()) {
                    return abortUnresolved(written, releaseOnce);
                }
                final long now = System.nanoTime();
                if (!terminalCloseRequested && ((closeFuture != null && closeFuture.isDone()
                        && !closeFuture.isSuccess()) || now - closeDeadlineNanos >= 0L)) {
                    requestTerminalClose();
                    terminalCloseRequested = true;
                } else if (terminalCloseRequested && now - terminalCloseDeadlineNanos >= 0L) {
                    // Transport closure was not confirmed and the submitted write may still
                    // succeed; do not release its reservation or report a definitive abort.
                    return FlowWriteResult.INDETERMINATE;
                }
                try {
                    written.get(50L, TimeUnit.MILLISECONDS);
                } catch (final TimeoutException ignored) {
                    // poll the close state as well
                } catch (final ExecutionException e) {
                    return FlowWriteResult.ABORTED;
                } catch (final InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private FlowWriteResult resolveWritten(final CompletableFuture<Void> written) {
        return written.isDone() && !written.isCompletedExceptionally()
                ? FlowWriteResult.COMMITTED : FlowWriteResult.ABORTED;
    }

    private FlowWriteResult abortUnresolved(final CompletableFuture<Void> written, final Runnable releaseOnce) {
        releaseOnce.run();
        if (!written.completeExceptionally(new WriteCancelledException())) {
            return resolveWritten(written);
        }
        return FlowWriteResult.ABORTED;
    }

    private void requestTerminalClose() {
        try {
            if (context.executor().inEventLoop()) {
                closeNormallyOnEventLoop();
            } else {
                context.executor().execute(this::closeNormallyOnEventLoop);
            }
        } catch (final RuntimeException e) {
            context.close();
        }
    }

    private void closeNormallyOnEventLoop() {
        try {
            // Invoke the normal Netty close path on the event loop. Unlike closeForcibly(),
            // unsafe.close(promise) performs full teardown: the close future is completed,
            // pending outbound writes are failed, and channelInactive is fired through the
            // pipeline so admission reservations and delegates are released.
            context.channel().unsafe().close(context.channel().newPromise());
        } catch (final RuntimeException e) {
            context.close();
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

    private void writeFrame(final String opcode, final byte[] payload, final Runnable releaseReservation,
                            final CompletableFuture<Void> completion) {
        if (!context.channel().isActive()) {
            releaseReservation.run();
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
                releaseReservation.run();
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
            releaseReservation.run();
            context.close();
            if (completion != null) {
                completion.completeExceptionally(e);
            }
        }
    }

    private static final class WriteCancelledException extends Exception {
        private WriteCancelledException() {
            super("Remote write was cancelled before submission");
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
    public void failOverload(final String reason) {
        overloadFailureHandler.accept(reason);
    }

    @Override
    public void close() {
        context.close();
    }

    long lastWriteNanos() {
        return lastWriteNanos;
    }
}
