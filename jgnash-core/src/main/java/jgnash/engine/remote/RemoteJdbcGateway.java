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
import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import jgnash.util.DefaultDaemonThreadFactory;
import javax.net.ssl.SSLSession;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.GlobalEventExecutor;

/**
 * TLS 1.3 mutual-auth JDBC gateway. Relays authenticated, authorized, rate-limited
 * database traffic to the loopback-only internal database backend.
 */
public final class RemoteJdbcGateway {

    private static final Logger logger = Logger.getLogger(RemoteJdbcGateway.class.getName());
    private static final int MAX_PENDING_BYTES = 1_048_576;
    private static final int MAX_PENDING_FENCE_TERMINATIONS = 64;
    private static final int MAX_PENDING_FENCE_CALLBACKS = 64;
    private static final long FENCE_BARRIER_POLL_MILLIS = 10L;

    private final int listenPort;
    private final String backendHost;
    private final int backendPort;
    private final RemoteSecurityContext security;
    private final RemoteConnectionLimiter limiter;
    private final RemoteDatabaseAttemptThrottle throttle;
    private final ChannelGroup channels = new DefaultChannelGroup("jdbc-gateway", GlobalEventExecutor.INSTANCE);
    private final Object identityFenceLock = new Object();
    private final Object lifecycleLock = new Object();
    private final Object fenceExecutorLock = new Object();
    private final Map<String, Set<GatewayRelayHandler>> activeRelays = new HashMap<>();
    private final Map<String, FenceState> identityFences = new HashMap<>();
    private final BackendSessionBarrier backendSessionBarrier;
    private final AtomicInteger pendingRelayTerminations = new AtomicInteger();
    private final AtomicLong fenceEpoch = new AtomicLong();
    private ScheduledExecutorService fenceExecutor;
    private volatile boolean stopped;

    /**
     * Confirms that a database backend session for the gateway's local backend socket port has
     * finished closing or rolling back on the database server.
     */
    @FunctionalInterface
    public interface BackendSessionBarrier {
        boolean isTerminated(int localPort) throws Exception;
    }

    private static final class FenceState {
        private final String fingerprint;
        private final long generation;
        private final List<GatewayRelayHandler> relays = new ArrayList<>();
        private final List<Runnable> confirmed = new ArrayList<>();
        private final List<Consumer<Throwable>> failed = new ArrayList<>();
        private ScheduledFuture<?> timeoutFuture;
        private Throwable failure;
        private boolean ready;
        private boolean callbackDrainScheduled;
        private boolean failedPermanently;
        private Throwable permanentFailure;

        private FenceState(final String fingerprint, final long generation) {
            this.fingerprint = fingerprint;
            this.generation = generation;
        }
    }

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public RemoteJdbcGateway(final int listenPort, final String backendHost, final int backendPort,
                             final RemoteSecurityContext security, final RemoteConnectionLimiter limiter,
                             final RemoteDatabaseAttemptThrottle throttle) {
        this(listenPort, backendHost, backendPort, security, limiter, throttle, null);
    }

    public RemoteJdbcGateway(final int listenPort, final String backendHost, final int backendPort,
                             final RemoteSecurityContext security, final RemoteConnectionLimiter limiter,
                             final RemoteDatabaseAttemptThrottle throttle,
                             final BackendSessionBarrier backendSessionBarrier) {
        this.listenPort = listenPort;
        this.backendHost = backendHost;
        this.backendPort = backendPort;
        this.security = security;
        this.limiter = limiter;
        this.throttle = throttle;
        this.backendSessionBarrier = backendSessionBarrier;
    }

    public void start() throws RemoteSecurityException {
        if (security.role() != RemoteSecurityConfig.Role.SERVER) {
            throw new RemoteSecurityException("JDBC gateway requires a server security context");
        }
        // Hold the lifecycle lock across the complete bind and start transition so a
        // concurrent stop cannot drain the old generation while a new server is admitted.
        synchronized (lifecycleLock) {
            final EventLoopGroup newBoss = new NioEventLoopGroup(1);
            final EventLoopGroup newWorkers = new NioEventLoopGroup();
            final long generation;
            synchronized (identityFenceLock) {
                generation = fenceEpoch.incrementAndGet();
                stopped = false;
                identityFences.clear();
                activeRelays.clear();
                pendingRelayTerminations.set(0);
            }
            bossGroup = newBoss;
            workerGroup = newWorkers;
            final ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(newBoss, newWorkers)
                    .channel(NioServerSocketChannel.class)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(final SocketChannel socketChannel) {
                            final RemoteLimits limits = security.limits();
                            final RemotePreTlsGuard guard = new RemotePreTlsGuard(limiter, RemoteChannel.DATA,
                                    limits.handshakeTimeoutMillis());
                            socketChannel.pipeline().addLast("guard", guard);
                            final SslHandler sslHandler = new SslHandler(security.newServerEngine());
                            sslHandler.setHandshakeTimeoutMillis(limits.handshakeTimeoutMillis());
                            socketChannel.pipeline().addLast("ssl", sslHandler);
                            final GatewayRelayHandler relayHandler = new GatewayRelayHandler(guard, newWorkers,
                                    generation);
                            socketChannel.pipeline().addLast("relay", relayHandler);
                            sslHandler.handshakeFuture().addListener(future -> {
                                if (future.isSuccess()) {
                                    relayHandler.onTlsSuccessAsync();
                                } else {
                                    relayHandler.onFailureAsync();
                                }
                            });
                        }
                    });

            try {
                final ChannelFuture future = bootstrap.bind(listenPort);
                future.await();
                if (!future.isSuccess()) {
                    final Throwable cause = future.cause();
                    stop();
                    throw new RemoteSecurityException("Unable to bind secure JDBC gateway", cause);
                }
                serverChannel = future.channel();
                logger.info("Secure JDBC gateway started on port: " + listenPort);
            } catch (final RemoteSecurityException e) {
                stop();
                throw e;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                stop();
                throw new RemoteSecurityException("Unable to bind secure JDBC gateway", e);
            } catch (final RuntimeException e) {
                stop();
                throw new RemoteSecurityException("Unable to bind secure JDBC gateway", e);
            }
        }
    }

    /**
     * Terminates all active JDBC relay connections authenticated as the given certificate
     * identity and waits up to the timeout for their backend database work to terminate.
     * Relay registration is rejected while the identity is fenced. A timeout returns
     * {@code false} and keeps the identity fenced until the background confirmation completes.
     *
     * @return {@code true} if all affected database work terminated within the timeout
     */
    public boolean fenceIdentity(final String fingerprint, final long timeoutMillis) {
        if (fingerprint == null) {
            return true;
        }
        final CompletableFuture<Boolean> result = new CompletableFuture<>();
        fenceIdentity(fingerprint, timeoutMillis, () -> result.complete(true),
                error -> result.completeExceptionally(error));
        try {
            return result.get(Math.max(1L, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (final TimeoutException e) {
            return false;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (final ExecutionException e) {
            return false;
        }
    }

    /**
     * Asynchronously fences an identity. Callbacks are invoked off the caller's thread.
     * {@code confirmed} runs only after all affected database backend sessions have terminated;
     * {@code failed} reports timeout or a fencing error while the fence and closed-session locks
     * remain retained (fail closed).
     */
    public void fenceIdentity(final String fingerprint, final long timeoutMillis,
                              final Runnable confirmed, final Consumer<Throwable> failed) {
        if (fingerprint == null) {
            if (confirmed != null) {
                confirmed.run();
            }
            return;
        }
        FenceState newState = null;
        FenceState readyState = null;
        Throwable immediateFailure = null;
        synchronized (identityFenceLock) {
            FenceState existing = identityFences.get(fingerprint);
            if (existing == null) {
                existing = new FenceState(fingerprint, fenceEpoch.get());
                identityFences.put(fingerprint, existing);
                if (stopped) {
                    existing.failedPermanently = true;
                    existing.permanentFailure =
                            new IllegalStateException("JDBC gateway is stopped; identity fence unconfirmed");
                    existing.failure = existing.permanentFailure;
                    existing.ready = true;
                    immediateFailure = existing.permanentFailure;
                } else {
                    final Set<GatewayRelayHandler> active = activeRelays.get(fingerprint);
                    if (active != null) {
                        existing.relays.addAll(active);
                    }
                    if (confirmed != null) {
                        existing.confirmed.add(confirmed);
                    }
                    if (failed != null) {
                        existing.failed.add(failed);
                    }
                    newState = existing;
                }
            } else if (existing.failedPermanently) {
                immediateFailure = existing.permanentFailure;
            } else {
                final int pendingCallbacks = existing.confirmed.size() + existing.failed.size();
                final int addedCallbacks = (confirmed != null ? 1 : 0) + (failed != null ? 1 : 0);
                if (pendingCallbacks + addedCallbacks > MAX_PENDING_FENCE_CALLBACKS) {
                    immediateFailure = new IllegalStateException(
                            "Too many pending JDBC identity fence callbacks; retaining locks");
                } else {
                    if (confirmed != null) {
                        existing.confirmed.add(confirmed);
                    }
                    if (failed != null) {
                        if (existing.failure != null) {
                            immediateFailure = existing.failure;
                        } else {
                            existing.failed.add(failed);
                        }
                    }
                    if (existing.ready) {
                        readyState = existing;
                    }
                }
            }
        }
        if (immediateFailure != null) {
            if (failed != null) {
                try {
                    failed.accept(immediateFailure);
                } catch (final RuntimeException e) {
                    logger.log(Level.WARNING, "JDBC identity fence failure callback failed", e);
                }
            }
            return;
        }
        if (newState != null) {
            scheduleFence(newState, timeoutMillis);
        } else if (readyState != null) {
            scheduleCallbackDrain(readyState);
        }
    }

    private ScheduledExecutorService fenceExecutor(final long generation) {
        synchronized (fenceExecutorLock) {
            if (stopped || fenceEpoch.get() != generation) {
                throw new RejectedExecutionException("JDBC gateway generation is stopped");
            }
            if (fenceExecutor == null || fenceExecutor.isShutdown()) {
                fenceExecutor = Executors.newScheduledThreadPool(2,
                        new DefaultDaemonThreadFactory("jGnash JDBC Gateway Fence"));
            }
            return fenceExecutor;
        }
    }

    private void scheduleFence(final FenceState state, final long timeoutMillis) {
        final ScheduledExecutorService executor;
        try {
            executor = fenceExecutor(state.generation);
        } catch (final RuntimeException e) {
            failFencePermanently(state, e);
            return;
        }
        try {
            state.timeoutFuture = executor.schedule(() -> {
                synchronized (identityFenceLock) {
                    if (state.failedPermanently || state.ready || state.failure != null) {
                        return;
                    }
                }
                notifyFenceFailure(state,
                        new TimeoutException("JDBC identity fence timed out; retaining fence and locks "
                                + "until database termination is confirmed"));
            }, Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (final RejectedExecutionException e) {
            failFencePermanently(state, e);
            return;
        }
        for (final GatewayRelayHandler relay : new ArrayList<>(state.relays)) {
            relay.terminateForFence();
        }
        checkFenceReady(state);
    }

    private void checkFenceReady(final FenceState state) {
        boolean drain = false;
        synchronized (identityFenceLock) {
            if (state.failedPermanently || state.ready || !state.relays.isEmpty()) {
                return;
            }
            state.ready = true;
            drain = true;
        }
        if (drain) {
            scheduleCallbackDrain(state);
        }
    }

    private void scheduleCallbackDrain(final FenceState state) {
        synchronized (identityFenceLock) {
            if (state.failedPermanently || !state.ready || state.callbackDrainScheduled) {
                return;
            }
            state.callbackDrainScheduled = true;
        }
        try {
            fenceExecutor(state.generation).execute(() -> drainConfirmedCallbacks(state));
        } catch (final RuntimeException e) {
            synchronized (identityFenceLock) {
                state.callbackDrainScheduled = false;
            }
            failFencePermanently(state, e);
        }
    }

    private void drainConfirmedCallbacks(final FenceState state) {
        while (true) {
            final List<Runnable> callbacks;
            synchronized (identityFenceLock) {
                if (state.failedPermanently || !state.ready) {
                    state.callbackDrainScheduled = false;
                    return;
                }
                callbacks = new ArrayList<>(state.confirmed);
                state.confirmed.clear();
                if (callbacks.isEmpty()) {
                    state.callbackDrainScheduled = false;
                    identityFences.remove(state.fingerprint, state);
                    final ScheduledFuture<?> timeout = state.timeoutFuture;
                    state.timeoutFuture = null;
                    if (timeout != null) {
                        timeout.cancel(false);
                    }
                    return;
                }
            }
            for (final Runnable callback : callbacks) {
                try {
                    callback.run();
                } catch (final RuntimeException e) {
                    logger.log(Level.WARNING, "JDBC identity fence confirmation callback failed", e);
                }
            }
        }
    }

    private void failIdentityPermanentlyIfCurrent(final String fingerprint, final Throwable error,
                                                  final long generation) {
        if (fingerprint == null) {
            return;
        }
        FenceState state;
        synchronized (identityFenceLock) {
            if (fenceEpoch.get() != generation) {
                return;
            }
            state = identityFences.get(fingerprint);
            if (state == null) {
                state = new FenceState(fingerprint, generation);
                identityFences.put(fingerprint, state);
            }
        }
        failFencePermanently(state, error);
    }

    private void failFencePermanently(final FenceState state, final Throwable error) {
        final List<Consumer<Throwable>> callbacks;
        synchronized (identityFenceLock) {
            if (state.failedPermanently) {
                return;
            }
            state.failedPermanently = true;
            state.permanentFailure = error;
            state.failure = error;
            state.ready = true;
            state.callbackDrainScheduled = false;
            state.relays.clear();
            state.confirmed.clear();
            callbacks = new ArrayList<>(state.failed);
            state.failed.clear();
            final ScheduledFuture<?> timeout = state.timeoutFuture;
            state.timeoutFuture = null;
            if (timeout != null) {
                timeout.cancel(false);
            }
        }
        logger.log(stopped ? Level.WARNING : Level.SEVERE,
                "JDBC identity fence failed; retaining fence and locks", error);
        notifyCallbacks(callbacks, error);
    }

    private void notifyFenceFailure(final FenceState state, final Throwable error) {
        final List<Consumer<Throwable>> callbacks;
        synchronized (identityFenceLock) {
            if (state.failedPermanently || state.failure != null || state.ready) {
                return;
            }
            state.failure = error;
            callbacks = new ArrayList<>(state.failed);
            state.failed.clear();
        }
        notifyCallbacks(callbacks, error);
    }

    private static void notifyCallbacks(final List<Consumer<Throwable>> callbacks, final Throwable error) {
        for (final Consumer<Throwable> callback : callbacks) {
            try {
                callback.accept(error);
            } catch (final RuntimeException e) {
                logger.log(Level.WARNING, "JDBC identity fence failure callback failed", e);
            }
        }
    }

    private boolean reservePendingTermination() {
        synchronized (identityFenceLock) {
            final int current = pendingRelayTerminations.get();
            if (current >= MAX_PENDING_FENCE_TERMINATIONS) {
                return false;
            }
            pendingRelayTerminations.set(current + 1);
            return true;
        }
    }

    private void releasePendingTermination(final long epoch) {
        synchronized (identityFenceLock) {
            if (fenceEpoch.get() == epoch) {
                pendingRelayTerminations.updateAndGet(value -> Math.max(0, value - 1));
            }
        }
    }

    private void releasePendingTermination() {
        releasePendingTermination(fenceEpoch.get());
    }

    private boolean registerRelay(final String fingerprint, final GatewayRelayHandler relay) {
        synchronized (identityFenceLock) {
            if (stopped || fenceEpoch.get() != relay.generation
                    || identityFences.containsKey(fingerprint)
                    || !reservePendingTermination()) {
                return false;
            }
            activeRelays.computeIfAbsent(fingerprint, ignored -> new HashSet<>()).add(relay);
            relay.teardownReserved = true;
            relay.teardownReservationEpoch = relay.generation;
            relay.registered = true;
            return true;
        }
    }

    private void confirmRelayTermination(final String fingerprint, final GatewayRelayHandler relay,
                                         final long generation) {
        if (fingerprint == null) {
            return;
        }
        FenceState drainState = null;
        synchronized (identityFenceLock) {
            if (fenceEpoch.get() != generation) {
                return;
            }
            final Set<GatewayRelayHandler> active = activeRelays.get(fingerprint);
            if (active != null) {
                active.remove(relay);
                if (active.isEmpty()) {
                    activeRelays.remove(fingerprint);
                }
            }
            final FenceState state = identityFences.get(fingerprint);
            if (state != null && !state.failedPermanently && !state.ready) {
                state.relays.remove(relay);
                if (state.relays.isEmpty()) {
                    state.ready = true;
                    drainState = state;
                }
            }
        }
        if (drainState != null) {
            scheduleCallbackDrain(drainState);
        }
    }

    public void stop() {
        final List<FenceState> states;
        // Serialize the complete teardown with start so a new generation cannot admit relays
        // until this generation's Netty groups, fence scheduler, registry, and reservations
        // have been fully drained. Teardown workers only use fenceExecutorLock and
        // identityFenceLock, never lifecycleLock.
        synchronized (lifecycleLock) {
            stopped = true;
            final Channel server = serverChannel;
            serverChannel = null;
            final EventLoopGroup boss = bossGroup;
            bossGroup = null;
            final EventLoopGroup workers = workerGroup;
            workerGroup = null;
            if (server != null) {
                server.close().syncUninterruptibly();
            }
            if (channels != null) {
                channels.close().syncUninterruptibly();
            }
            if (boss != null) {
                boss.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            }
            if (workers != null) {
                workers.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            }
            final ScheduledExecutorService executor;
            synchronized (fenceExecutorLock) {
                executor = fenceExecutor;
                fenceExecutor = null;
            }
            if (executor != null) {
                executor.shutdownNow();
            }
            synchronized (identityFenceLock) {
                states = new ArrayList<>(identityFences.values());
                identityFences.clear();
                activeRelays.clear();
                fenceEpoch.incrementAndGet();
                pendingRelayTerminations.set(0);
            }
        }
        final IllegalStateException error =
                new IllegalStateException("JDBC gateway stopped before identity fence confirmed");
        for (final FenceState state : states) {
            failFencePermanently(state, error);
        }
    }

    private final class GatewayRelayHandler extends ChannelInboundHandlerAdapter {

        private final RemotePreTlsGuard guard;
        private final EventLoopGroup relayWorkerGroup;
        private final long generation;
        private final Object lock = new Object();
        private final Deque<ByteBuf> pending = new ArrayDeque<>();
        private final AtomicLong frontendToBackendBytes = new AtomicLong();
        private final AtomicLong backendToFrontendBytes = new AtomicLong();
        private long pendingBytes;
        private ChannelHandlerContext context;
        private volatile boolean failed;
        private boolean cleaned;
        private boolean tlsComplete;
        private Channel backendChannel;
        private RemoteDatabaseAttemptThrottle.Permit permit;
        private volatile String identityFingerprint;
        private volatile boolean registered;
        private boolean teardownReserved;
        private long teardownReservationEpoch;
        private volatile int backendLocalPort = -1;
        private final AtomicBoolean terminationScheduled = new AtomicBoolean();
        private final CompletableFuture<Void> terminated = new CompletableFuture<>();

        private GatewayRelayHandler(final RemotePreTlsGuard guard, final EventLoopGroup relayWorkerGroup,
                                    final long generation) {
            this.guard = guard;
            this.relayWorkerGroup = relayWorkerGroup;
            this.generation = generation;
        }

        @Override
        public void handlerAdded(final ChannelHandlerContext ctx) {
            this.context = ctx;
        }

        @Override
        public void channelActive(final ChannelHandlerContext ctx) throws Exception {
            this.context = ctx;
            channels.add(ctx.channel());
            super.channelActive(ctx);
        }

        void onFailureAsync() {
            runOnEventLoop(() -> {
                if (!tlsComplete && !failed) {
                    guard.recordFailure();
                }
                failed = true;
                if (context != null) {
                    context.close();
                }
            });
        }

        void onTlsSuccessAsync() {
            runOnEventLoop(this::processTlsSuccess);
        }

        private void runOnEventLoop(final Runnable task) {
            if (context == null) {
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
                final X509Certificate certificate = RemoteTlsSupport.extractPeerCertificate(sslSession);
                RemoteTlsSupport.validatePeerCertificate(certificate, true, new Date());
                security.policy().authorize(certificate, RemoteCapability.DATA);
                tlsComplete = true;

                final String fingerprint = RemoteAuthorizationPolicy.fingerprint(certificate);
                identityFingerprint = fingerprint;
                if (!registerRelay(fingerprint, this)) {
                    identityFingerprint = null;
                    logger.warning("Rejected database connection for a fenced certificate identity");
                    context.close();
                    return;
                }
                final String ip = RemotePreTlsGuard.remoteIp(context.channel().remoteAddress());
                final RemoteDatabaseAttemptThrottle.Permit acquired = throttle.tryAcquire(fingerprint, ip);
                if (acquired == null) {
                    logger.warning("Remote database connection attempt throttled");
                    context.close();
                    return;
                }
                synchronized (lock) {
                    permit = acquired;
                }
                guard.markAuthenticated();
                context.channel().config().setAutoRead(false);
                connectBackend();
            } catch (final Exception e) {
                guard.recordFailure();
                logger.warning("Remote database connection rejected: " + e.getClass().getSimpleName());
                context.close();
            }
        }

        private void connectBackend() {
            final Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(relayWorkerGroup)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, security.limits().handshakeTimeoutMillis())
                    .option(ChannelOption.TCP_NODELAY, true)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(final SocketChannel socketChannel) {
                            socketChannel.pipeline().addLast(new BackendRelayHandler(GatewayRelayHandler.this));
                        }
                    });
            bootstrap.connect(backendHost, backendPort).addListener(future -> {
                if (future.isSuccess()) {
                    final Channel backend = ((ChannelFuture) future).channel();
                    final RemoteDatabaseAttemptThrottle.Permit connectedPermit;
                    synchronized (lock) {
                        connectedPermit = permit;
                        permit = null;
                        if (failed || cleaned) {
                            backend.close();
                        } else {
                            backendChannel = backend;
                            final InetSocketAddress localAddress = (InetSocketAddress) backend.localAddress();
                            if (localAddress != null) {
                                backendLocalPort = localAddress.getPort();
                            }
                            final long queued = pendingBytes;
                            pendingBytes = 0;
                            frontendToBackendBytes.addAndGet(queued);
                            while (!pending.isEmpty()) {
                                final ByteBuf buffered = pending.poll();
                                final int size = buffered.readableBytes();
                                backend.write(buffered).addListener(writeFuture -> {
                                    frontendToBackendBytes.addAndGet(-size);
                                    if (!writeFuture.isSuccess()) {
                                        closeBoth();
                                    } else {
                                        updateFlowControl();
                                    }
                                });
                            }
                            backend.flush();
                        }
                    }
                    if (connectedPermit != null) {
                        connectedPermit.release();
                    }
                    if (!failed && backend.isActive()) {
                        updateFlowControl();
                    }
                } else {
                    logger.warning("Database backend connection failed");
                    context.executor().execute(this::closeBoth);
                }
            });
        }

        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
            if (!(msg instanceof ByteBuf buffer)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            if (failed) {
                buffer.release();
                return;
            }
            final int bytes = buffer.readableBytes();
            Channel backend;
            synchronized (lock) {
                if (backendChannel != null && backendChannel.isActive()) {
                    backend = backendChannel;
                } else {
                    if (pendingBytes + bytes > MAX_PENDING_BYTES) {
                        buffer.release();
                        closeBoth();
                        return;
                    }
                    pending.add(buffer);
                    pendingBytes += bytes;
                    return;
                }
            }
            if (frontendToBackendBytes.addAndGet(bytes) > MAX_PENDING_BYTES) {
                frontendToBackendBytes.addAndGet(-bytes);
                buffer.release();
                closeBoth();
                return;
            }
            backend.writeAndFlush(buffer).addListener(future -> {
                frontendToBackendBytes.addAndGet(-bytes);
                if (!future.isSuccess()) {
                    closeBoth();
                } else {
                    updateFlowControl();
                }
            });
            updateFlowControl();
        }

        void relayFromBackend(final Object msg) {
            if (failed || context == null || !context.channel().isActive()) {
                ReferenceCountUtil.release(msg);
                return;
            }
            if (!(msg instanceof ByteBuf buffer)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            final int bytes = buffer.readableBytes();
            if (backendToFrontendBytes.addAndGet(bytes) > MAX_PENDING_BYTES) {
                backendToFrontendBytes.addAndGet(-bytes);
                buffer.release();
                closeBoth();
                return;
            }
            context.writeAndFlush(buffer).addListener(future -> {
                backendToFrontendBytes.addAndGet(-bytes);
                if (!future.isSuccess()) {
                    closeBoth();
                } else {
                    updateFlowControl();
                }
            });
            updateFlowControl();
        }

        void updateFlowControl() {
            final Channel backend;
            final Channel frontend = context == null ? null : context.channel();
            synchronized (lock) {
                backend = backendChannel;
            }
            if (failed || backend == null || !backend.isActive() || frontend == null || !frontend.isActive()) {
                return;
            }
            final boolean pauseFrontend = !backend.isWritable()
                    || frontendToBackendBytes.get() >= MAX_PENDING_BYTES;
            final boolean pauseBackend = !frontend.isWritable()
                    || backendToFrontendBytes.get() >= MAX_PENDING_BYTES;
            setAutoRead(frontend, !pauseFrontend);
            setAutoRead(backend, !pauseBackend);
        }

        private static void setAutoRead(final Channel channel, final boolean autoRead) {
            if (channel == null) {
                return;
            }
            final io.netty.channel.EventLoop eventLoop = channel.eventLoop();
            if (eventLoop.inEventLoop()) {
                applyAutoRead(channel, autoRead);
            } else if (!eventLoop.isShuttingDown()) {
                try {
                    eventLoop.execute(() -> applyAutoRead(channel, autoRead));
                } catch (final java.util.concurrent.RejectedExecutionException ignored) {
                    // event loop is shutting down
                }
            }
        }

        private static void applyAutoRead(final Channel channel, final boolean autoRead) {
            if (channel.isActive() && channel.config().isAutoRead() != autoRead) {
                channel.config().setAutoRead(autoRead);
            }
        }

        void closeBoth() {
            final Channel backend;
            synchronized (lock) {
                failed = true;
                backend = backendChannel;
            }
            if (backend != null) {
                backend.close();
            }
            if (context != null) {
                context.close();
            }
        }

        void terminateForFence() {
            if (!registered) {
                terminated.complete(null);
                return;
            }
            final Channel backend;
            final int port;
            final String fingerprint = identityFingerprint;
            synchronized (lock) {
                failed = true;
                backend = backendChannel;
                port = backendLocalPort;
            }
            closeBoth();
            completeTermination(backend, port, fingerprint, terminated);
        }

        private void completeTermination(final Channel backend, final int localPort,
                                         final String fingerprint, final CompletableFuture<Void> termination) {
            if (!terminationScheduled.compareAndSet(false, true)) {
                return;
            }
            boolean stoppedNow;
            boolean staleGeneration = false;
            boolean capacityExhausted = false;
            long reservationEpoch = 0L;
            synchronized (identityFenceLock) {
                staleGeneration = fenceEpoch.get() != generation;
                stoppedNow = stopped;
                if (staleGeneration) {
                    teardownReserved = false;
                } else if (stoppedNow) {
                    teardownReserved = false;
                } else if (teardownReserved) {
                    // Admission already reserved this relay's teardown slot; ordinary close
                    // pressure from other relays cannot revoke it.
                    teardownReserved = false;
                    reservationEpoch = teardownReservationEpoch;
                } else if (reservePendingTermination()) {
                    reservationEpoch = generation;
                } else {
                    capacityExhausted = true;
                }
            }
            if (staleGeneration) {
                termination.completeExceptionally(new IllegalStateException("JDBC gateway generation stopped"));
                return;
            }
            if (stoppedNow) {
                termination.completeExceptionally(new IllegalStateException("JDBC gateway is stopped"));
                return;
            }
            if (capacityExhausted) {
                final IllegalStateException error = new IllegalStateException(
                        "JDBC relay termination capacity exhausted; retaining identity fence");
                termination.completeExceptionally(error);
                if (fingerprint != null) {
                    failIdentityPermanentlyIfCurrent(fingerprint, error, generation);
                }
                return;
            }
            final long epoch = reservationEpoch;
            final class WaitTask implements Runnable {
                private final AtomicBoolean settled = new AtomicBoolean();
                private final AtomicReference<ScheduledFuture<?>> scheduled = new AtomicReference<>();

                private void start() {
                    try {
                        final ScheduledFuture<?> future = fenceExecutor(generation).scheduleWithFixedDelay(
                                this, 0L, FENCE_BARRIER_POLL_MILLIS, TimeUnit.MILLISECONDS);
                        scheduled.set(future);
                        if (settled.get()) {
                            future.cancel(false);
                        }
                    } catch (final RuntimeException e) {
                        settle(false, e);
                    }
                }

                @Override
                public void run() {
                    if (settled.get()) {
                        return;
                    }
                    if (fenceEpoch.get() != generation) {
                        settle(false, new IllegalStateException("JDBC gateway generation stopped"));
                        return;
                    }
                    if (stopped) {
                        settle(false, new IllegalStateException("JDBC gateway is stopped"));
                        return;
                    }
                    try {
                        if (backend != null && !backend.closeFuture().isDone()) {
                            return;
                        }
                        if (backendSessionBarrier != null && localPort > 0
                                && !backendSessionBarrier.isTerminated(localPort)) {
                            return;
                        }
                    } catch (final Throwable t) {
                        settle(false, t);
                        return;
                    }
                    settle(true, null);
                }

                private void settle(final boolean success, final Throwable error) {
                    if (!settled.compareAndSet(false, true)) {
                        return;
                    }
                    final ScheduledFuture<?> future = scheduled.get();
                    if (future != null) {
                        future.cancel(false);
                    }
                    final boolean stale = fenceEpoch.get() != generation;
                    if (!stale) {
                        releasePendingTermination(epoch);
                    }
                    if (success) {
                        if (!stale) {
                            confirmRelayTermination(fingerprint, GatewayRelayHandler.this, generation);
                        }
                        termination.complete(null);
                    } else {
                        termination.completeExceptionally(error);
                        if (!stale && !stopped && fingerprint != null) {
                            failIdentityPermanentlyIfCurrent(fingerprint, error, generation);
                        }
                    }
                }
            }
            new WaitTask().start();
        }

        boolean awaitTerminated(final long timeoutNanos) {
            if (terminated.isDone()) {
                return true;
            }
            if (timeoutNanos <= 0L) {
                return false;
            }
            try {
                terminated.get(timeoutNanos, TimeUnit.NANOSECONDS);
                return true;
            } catch (final TimeoutException e) {
                return false;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (final ExecutionException e) {
                return false;
            }
        }

        @Override
        public void channelWritabilityChanged(final ChannelHandlerContext ctx) throws Exception {
            updateFlowControl();
            super.channelWritabilityChanged(ctx);
        }

        void backendClosed() {
            synchronized (lock) {
                backendChannel = null;
            }
            if (context != null) {
                context.close();
            }
        }

        @Override
        public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
            failed = true;
            final Channel backend;
            synchronized (lock) {
                if (cleaned) {
                    backend = null;
                } else {
                    cleaned = true;
                    backend = backendChannel;
                    backendChannel = null;
                    if (permit != null) {
                        permit.release();
                        permit = null;
                    }
                    while (!pending.isEmpty()) {
                        ReferenceCountUtil.release(pending.poll());
                    }
                    pendingBytes = 0;
                }
            }
            frontendToBackendBytes.set(0);
            backendToFrontendBytes.set(0);
            if (backend != null) {
                backend.close();
            }
            if (registered) {
                completeTermination(backend, backendLocalPort, identityFingerprint, terminated);
            } else {
                terminated.complete(null);
            }
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
            if (!tlsComplete) {
                guard.recordFailure();
            }
            logger.log(Level.FINE, "Secure JDBC gateway connection error", cause);
            ctx.close();
        }
    }

    private final class BackendRelayHandler extends ChannelInboundHandlerAdapter {

        private final GatewayRelayHandler owner;

        private BackendRelayHandler(final GatewayRelayHandler owner) {
            this.owner = owner;
        }

        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
            owner.relayFromBackend(msg);
        }

        @Override
        public void channelWritabilityChanged(final ChannelHandlerContext ctx) throws Exception {
            owner.updateFlowControl();
            super.channelWritabilityChanged(ctx);
        }

        @Override
        public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
            owner.backendClosed();
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
            logger.log(Level.FINE, "Database backend relay error", cause);
            ctx.close();
        }
    }
}
