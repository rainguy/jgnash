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
package jgnash.engine.concurrent;

import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.function.Consumer;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import jgnash.engine.remote.RemoteAuthorizationPolicy;
import jgnash.engine.remote.RemoteCapability;
import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteConnectionLimiter;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteNettySupport;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteProtocol;
import jgnash.engine.remote.RemoteSecurityConfig;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.engine.remote.RemoteServerDelegate;
import jgnash.engine.remote.RemoteSession;

import io.netty.bootstrap.ServerBootstrap;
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
import io.netty.util.concurrent.GlobalEventExecutor;

/**
 * Secure distributed Lock Server.
 *
 * <p>Accepts only TLS 1.3 mutually authenticated sessions authorized with the {@code LOCK}
 * capability. Lock ownership is bound to the authenticated session and client thread id; a
 * session cannot release another session's locks. Pending lock requests are bounded.
 *
 * @author Craig Cavanaugh
 */
public class DistributedLockServer {

    private static final Logger logger = Logger.getLogger(DistributedLockServer.class.getName());

    static final String LOCK = "LOCK";
    static final String UNLOCK = "UNLOCK";
    static final String LOCK_TYPE_READ = "READ";
    static final String LOCK_TYPE_WRITE = "WRITE";

    private static final Pattern THREAD_ID_PATTERN = Pattern.compile("[0-9]{1,20}");
    private static final int MAX_LOCK_ID_BYTES = 512;

    private final int port;
    private final RemoteSecurityContext security;
    private final RemoteConnectionLimiter limiter;
    private final RemoteLimits limits;
    private final LockRegistry registry;
    private final LockManager inProcessLockManager;
    private final Map<String, RemoteSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, Set<AtomicBoolean>> pendingBySession = new ConcurrentHashMap<>();
    private final ChannelGroup channelGroup = new DefaultChannelGroup("lock-server", GlobalEventExecutor.INSTANCE);

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private ExecutorService requestExecutor;
    private Semaphore pendingRequests;
    private Semaphore pendingReleases;
    private volatile IdentityFence identityFence;
    private volatile boolean started;

    /**
     * Asynchronous certificate-identity fence. The fence must invoke {@code confirmed} only
     * after stale database work for the identity has actually terminated or rolled back; until
     * then the closed session's locks stay held. Timeout or failure must not confirm release.
     */
    @FunctionalInterface
    public interface IdentityFence {
        void fence(String fingerprint, Runnable confirmed, Consumer<Throwable> failed);
    }

    public DistributedLockServer(final int port, final RemoteSecurityContext security) {
        this(port, security, new RemoteConnectionLimiter(security.limits()));
    }

    public DistributedLockServer(final int port, final RemoteSecurityContext security,
                                 final RemoteConnectionLimiter limiter) {
        this.port = port;
        this.security = Objects.requireNonNull(security, "security");
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        this.limits = security.limits();
        this.registry = new LockRegistry(limits.maxLockEntriesPerSession(), limits.maxLockEntriesTotal(),
                limits.maxLockOwnersPerSession(), limits.maxLockOwnersTotal(), limits.maxLockHoldsPerOwner());
        this.inProcessLockManager = new RegistryLockManager(registry, "local",
                limits.maxLockWaitSeconds() * 1000L);
    }

    /**
     * Returns an in-process lock manager backed by the same registry as remote sessions.
     * Used by the server-side engine so it never opens a TLS client connection to itself.
     */
    public LockManager getInProcessLockManager() {
        return inProcessLockManager;
    }

    /**
     * Installs a fence invoked with the peer certificate fingerprint before a closed session's
     * locks are released, ensuring stale backend work from that identity is terminated first.
     */
    public void setIdentityFence(final IdentityFence fence) {
        this.identityFence = fence;
    }

    public synchronized boolean startServer() {
        if (started) {
            return true;
        }
        if (security.role() != RemoteSecurityConfig.Role.SERVER) {
            logger.severe("Distributed lock server requires a server security context");
            return false;
        }

        pendingRequests = new Semaphore(limits.maxLockPendingRequests());
        pendingReleases = new Semaphore(limits.maxLockPendingRequests());
        requestExecutor = Executors.newVirtualThreadPerTaskExecutor();
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();
        final LockServerDelegate delegate = new LockServerDelegate();

        final ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel socketChannel) {
                        socketChannel.pipeline().addLast("channels", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(final ChannelHandlerContext ctx) throws Exception {
                                channelGroup.add(ctx.channel());
                                super.channelActive(ctx);
                            }
                        });
                        RemoteNettySupport.initializeServerChannel(socketChannel, security, limiter,
                                RemoteChannel.LOCK, delegate);
                    }
                });

        try {
            final ChannelFuture future = bootstrap.bind(port);
            future.await();
            if (future.isSuccess()) {
                serverChannel = future.channel();
                started = true;
                logger.info("Secure distributed lock server started on port: " + port);
                return true;
            }
            logger.log(Level.SEVERE, "Unable to bind the secure lock server", future.cause());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.log(Level.SEVERE, "Interrupted starting the secure lock server", e);
        }
        stopServer();
        return false;
    }

    public synchronized void stopServer() {
        started = false;
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        channelGroup.close().syncUninterruptibly();
        // Route shutdown through the same idempotent close/fence path as channel teardown.
        // A close future can complete before channelInactive starts the asynchronous identity
        // fence; releasing directly here would expose locks while backend work is unconfirmed.
        for (final RemoteSession session : new java.util.ArrayList<>(sessions.values())) {
            beginSessionClose(session);
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            workerGroup = null;
        }
        if (requestExecutor != null) {
            requestExecutor.shutdownNow();
            requestExecutor = null;
        }
        pendingRequests = null;
        pendingReleases = null;
        logger.info("Distributed Lock Server Stopped");
    }

    private boolean sendResult(final RemoteSession session, final String requestId, final String status) {
        try {
            session.send(RemoteOpcodes.LOCK_RESULT, RemoteProtocol.payloadUtf8(requestId + ' ' + status));
            return true;
        } catch (final RemoteSecurityException e) {
            logger.log(Level.FINE, "Unable to send lock result", e);
            return false;
        }
    }

    void processFrame(final RemoteSession session, final RemoteFrame frame) {
        try {
            session.requireCapability(RemoteCapability.LOCK);
            if (RemoteOpcodes.isHeartbeat(frame.opcode())) {
                return;
            }
            if (!RemoteOpcodes.LOCK.equals(frame.opcode())) {
                throw new RemoteSecurityException("Unsupported lock opcode");
            }

            final String text = RemoteProtocol.decodeUtf8(frame.payload(), limits.maxMessageBytes());
            final String[] fields = RemoteProtocol.strictFields(text, 5);
            final String requestId = fields[0];
            RemoteProtocol.validateRequestId(requestId);
            final String action = fields[1];
            if (!LOCK.equals(action) && !UNLOCK.equals(action)) {
                throw new RemoteSecurityException("Unsupported lock action");
            }
            final String lockId = RemoteProtocol.decodeBase64Url(fields[2], MAX_LOCK_ID_BYTES);
            validateLockId(lockId);
            final String threadId = fields[3];
            if (!THREAD_ID_PATTERN.matcher(threadId).matches()) {
                throw new RemoteSecurityException("Invalid remote lock thread identifier");
            }
            final String type = fields[4];
            final boolean write;
            if (LOCK_TYPE_WRITE.equals(type)) {
                write = true;
            } else if (LOCK_TYPE_READ.equals(type)) {
                write = false;
            } else {
                throw new RemoteSecurityException("Invalid remote lock type");
            }

            final String owner = session.getSessionId() + ':' + threadId;
            final ExecutorService executor = requestExecutor;
            if (executor == null) {
                sendResult(session, requestId, "BUSY");
                return;
            }

            if (UNLOCK.equals(action)) {
                final Semaphore releases = pendingReleases;
                if (releases == null || !releases.tryAcquire()) {
                    sendResult(session, requestId, "BUSY");
                    return;
                }
                try {
                    executor.execute(() -> {
                        try {
                            sendResult(session, requestId,
                                    registry.release(lockId, owner, write) ? "OK" : "ERROR");
                        } finally {
                            releases.release();
                        }
                    });
                } catch (final RejectedExecutionException e) {
                    releases.release();
                    sendResult(session, requestId, "BUSY");
                }
                return;
            }

            final Semaphore pending = pendingRequests;
            if (pending == null || !pending.tryAcquire()) {
                sendResult(session, requestId, "BUSY");
                return;
            }
            final AtomicBoolean cancelled = new AtomicBoolean(false);
            final String sessionId = session.getSessionId();
            final Set<AtomicBoolean> sessionPending =
                    pendingBySession.computeIfAbsent(sessionId, k -> ConcurrentHashMap.newKeySet());
            sessionPending.add(cancelled);
            try {
                executor.execute(() -> {
                    try {
                        final LockRegistry.Result result = registry.acquire(lockId, owner, write,
                                limits.maxLockWaitSeconds() * 1000L, cancelled::get);
                        final boolean cancelledAfter = cancelled.get();
                        if (cancelledAfter && result == LockRegistry.Result.OK) {
                            registry.release(lockId, owner, write);
                        }
                        final String reply = cancelledAfter ? "ERROR" : switch (result) {
                            case OK -> "OK";
                            case TIMEOUT -> "TIMEOUT";
                            case BUSY -> "BUSY";
                            case ERROR -> "ERROR";
                        };
                        if (!sendResult(session, requestId, reply)) {
                            if ("OK".equals(reply)) {
                                registry.release(lockId, owner, write);
                                logger.warning("Rolled back undeliverable lock grant after reply failure");
                            }
                            session.close();
                        }
                    } finally {
                        sessionPending.remove(cancelled);
                        pending.release();
                    }
                });
            } catch (final RejectedExecutionException e) {
                sessionPending.remove(cancelled);
                pending.release();
                sendResult(session, requestId, "BUSY");
            }
        } catch (final RemoteSecurityException e) {
            session.failProtocol(e.getMessage());
        } catch (final RuntimeException e) {
            session.failProtocol("Malformed remote lock request");
        }
    }

    private final class LockServerDelegate implements RemoteServerDelegate {

        @Override
        public void onSessionEstablished(final RemoteSession session) {
            sessions.put(session.getSessionId(), session);
            logger.log(Level.INFO, "Remote lock session established for principal: {0}", session.getPrincipal());
        }

        @Override
        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
            processFrame(session, frame);
        }

        @Override
        public void onClosed(final RemoteSession session) {
            beginSessionClose(session);
        }
    }

    private void beginSessionClose(final RemoteSession session) {
        final String sessionId = session.getSessionId();
        if (!sessions.remove(sessionId, session)) {
            return;
        }
        final Set<AtomicBoolean> sessionPending = pendingBySession.remove(sessionId);
        if (sessionPending != null) {
            for (final AtomicBoolean cancelled : sessionPending) {
                cancelled.set(true);
            }
        }
        final Runnable release = () -> {
            final int released = registry.releaseSession(sessionId);
            if (released > 0) {
                logger.log(Level.WARNING, "Released {0} stale lock(s) for closed remote session", released);
            }
        };
        final IdentityFence fence = identityFence;
        if (fence != null && session.getPeerCertificate() != null) {
            try {
                fence.fence(RemoteAuthorizationPolicy.fingerprint(session.getPeerCertificate()), release,
                        error -> logger.log(Level.SEVERE,
                                "Lock identity fence did not confirm; retaining locks for closed session",
                                error));
            } catch (final Exception e) {
                // Fail closed: do not release the session's holds without a confirmed fence.
                logger.log(Level.SEVERE,
                        "Unable to fence closed lock session identity; retaining locks", e);
            }
        } else {
            release.run();
        }
    }

    private static void validateLockId(final String lockId) throws RemoteSecurityException {
        if (lockId == null || lockId.isEmpty() || lockId.length() > MAX_LOCK_ID_BYTES) {
            throw new RemoteSecurityException("Invalid remote lock identifier");
        }
        for (int i = 0; i < lockId.length(); i++) {
            final char c = lockId.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new RemoteSecurityException("Invalid remote lock identifier");
            }
        }
    }
}
