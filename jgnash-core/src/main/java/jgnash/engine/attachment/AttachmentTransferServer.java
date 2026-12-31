package jgnash.engine.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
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
import jgnash.engine.Engine;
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
import jgnash.util.DefaultDaemonThreadFactory;

/**
 * Secure TLS 1.3 mutual-auth attachment server with bounded, atomic transfers.
 */
public final class AttachmentTransferServer {

    private static final Logger logger = Logger.getLogger(AttachmentTransferServer.class.getName());

    private static final String OK = "OK";
    private static final String ERROR = "ERROR";
    private static final String INVALID = "INVALID";
    private static final String TOO_LARGE = "TOO_LARGE";
    private static final String BUSY = "BUSY";
    private static final String TIMEOUT = "TIMEOUT";
    private static final String NOT_FOUND = "NOT_FOUND";
    private static final int MAX_QUEUED_FRAMES = 64;
    private static final int PAUSE_READS_THRESHOLD = 48;
    private static final int RESUME_READS_THRESHOLD = 16;
    private static final int UPLOAD_ACTIVE = 0;
    private static final int UPLOAD_FINALIZING = 1;
    private static final int UPLOAD_COMMITTED = 2;
    private static final int UPLOAD_ABORTED = 3;
    private static final int CLEANUP_THREADS = 2;
    private static final int MAX_CLEANUP_QUEUE = 64;
    private static final long DEFAULT_SESSION_DRAIN_TIMEOUT_MILLIS = 30_000L;
    private static final Object ROOT_RUNTIME_LOCK = new Object();
    private static final Map<String, RootRuntime> ROOT_RUNTIMES = new HashMap<>();
    private static final ExecutorService OVERFLOW_CLEANUP = Executors.newCachedThreadPool(
            new DefaultDaemonThreadFactory("jGnash Attachment Cleanup Overflow"));

    private final int port;
    private final AttachmentStore store;
    private final RemoteSecurityContext security;
    private final RemoteConnectionLimiter limiter;
    private final RemoteLimits limits;
    private final AttachmentManager attachmentManager;
    private final int cleanupThreads;
    private final int maxCleanupQueue;
    private final long sessionDrainTimeoutMillis;
    private final ChannelGroup channelGroup = new DefaultChannelGroup("attachment-server", GlobalEventExecutor.INSTANCE);
    private final Set<AttachmentServerDelegate> delegates = ConcurrentHashMap.newKeySet();
    private final Set<ThreadPoolExecutor> sessionExecutors = ConcurrentHashMap.newKeySet();
    private final AtomicInteger pendingCleanups = new AtomicInteger();
    private final Queue<Runnable> deferredCleanups = new ConcurrentLinkedQueue<>();
    private final Object cleanupShutdownLock = new Object();

    private Channel serverChannel;
    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private ScheduledExecutorService scheduler;
    private ExecutorService cleanupExecutor;
    private volatile Semaphore transferPermits;
    private volatile Semaphore cleanupSlots;
    private volatile Semaphore workerPermits;
    private volatile RootRuntime runtime;

    private static final class RootRuntime {
        private final String rootKey;
        private final int workerCapacity;
        private final int transferCapacity;
        private final int cleanupCapacity;
        private final Semaphore workerPermits;
        private final Semaphore transferPermits;
        private final Semaphore cleanupSlots;
        private int activeServers;
        private boolean sweepRunning;
        private boolean sweepRequested;
        private int sweepHolds;

        private RootRuntime(final String rootKey, final int workerCapacity, final int transferCapacity,
                            final int cleanupCapacity) {
            this.rootKey = rootKey;
            this.workerCapacity = workerCapacity;
            this.transferCapacity = transferCapacity;
            this.cleanupCapacity = cleanupCapacity;
            this.workerPermits = new AccountedSemaphore(workerCapacity);
            this.transferPermits = new AccountedSemaphore(transferCapacity);
            this.cleanupSlots = new AccountedSemaphore(cleanupCapacity);
        }

        private final class AccountedSemaphore extends Semaphore {
            private AccountedSemaphore(final int permits) {
                super(permits);
            }

            @Override
            public void release() {
                super.release();
                evictIfIdle(RootRuntime.this);
            }

            @Override
            public void release(final int permits) {
                super.release(permits);
                evictIfIdle(RootRuntime.this);
            }
        }

        private boolean sameCapacity(final int workers, final int transfers, final int cleanups) {
            return workerCapacity == workers && transferCapacity == transfers && cleanupCapacity == cleanups;
        }

        private boolean isIdle() {
            return activeServers == 0 && !sweepRunning && sweepHolds == 0
                    && workerPermits.availablePermits() == workerCapacity
                    && transferPermits.availablePermits() == transferCapacity
                    && cleanupSlots.availablePermits() == cleanupCapacity;
        }
    }

    private static void evictIfIdle(final RootRuntime candidate) {
        synchronized (ROOT_RUNTIME_LOCK) {
            if (candidate.activeServers == 0 && candidate.isIdle()) {
                ROOT_RUNTIMES.remove(candidate.rootKey, candidate);
            }
        }
    }

    private RootRuntime acquireRootRuntime(final String rootKey, final int workerCapacity,
                                           final int transferCapacity, final int cleanupCapacity) {
        synchronized (ROOT_RUNTIME_LOCK) {
            RootRuntime existing = ROOT_RUNTIMES.get(rootKey);
            if (existing == null) {
                existing = new RootRuntime(rootKey, workerCapacity, transferCapacity, cleanupCapacity);
                ROOT_RUNTIMES.put(rootKey, existing);
            } else if (!existing.sameCapacity(workerCapacity, transferCapacity, cleanupCapacity)) {
                if (!existing.isIdle()) {
                    logger.severe("Attachment server capacity mismatch while prior work for this root is still live");
                    return null;
                }
                existing = new RootRuntime(rootKey, workerCapacity, transferCapacity, cleanupCapacity);
                ROOT_RUNTIMES.put(rootKey, existing);
            }
            existing.activeServers++;
            return existing;
        }
    }

    private void releaseRootRuntime(final RootRuntime released) {
        if (released == null) {
            return;
        }
        synchronized (ROOT_RUNTIME_LOCK) {
            released.activeServers = Math.max(0, released.activeServers - 1);
            if (released.activeServers == 0 && released.isIdle()) {
                ROOT_RUNTIMES.remove(released.rootKey, released);
            }
        }
    }

    public AttachmentTransferServer(final int port, final Path attachmentPath,
                                    final RemoteSecurityContext security) {
        this(port, attachmentPath, security, new RemoteConnectionLimiter(security.limits()));
    }

    public AttachmentTransferServer(final int port, final Path attachmentPath,
                                    final RemoteSecurityContext security,
                                    final RemoteConnectionLimiter limiter) {
        this(port, security, limiter, new AttachmentStore(attachmentPath, security.limits()),
                CLEANUP_THREADS, MAX_CLEANUP_QUEUE);
    }

    AttachmentTransferServer(final int port, final RemoteSecurityContext security,
                             final RemoteConnectionLimiter limiter, final AttachmentStore store) {
        this(port, security, limiter, store, CLEANUP_THREADS, MAX_CLEANUP_QUEUE);
    }

    AttachmentTransferServer(final int port, final RemoteSecurityContext security,
                             final RemoteConnectionLimiter limiter, final AttachmentStore store,
                             final int cleanupThreads, final int maxCleanupQueue) {
        this(port, security, limiter, store, cleanupThreads, maxCleanupQueue,
                DEFAULT_SESSION_DRAIN_TIMEOUT_MILLIS);
    }

    AttachmentTransferServer(final int port, final RemoteSecurityContext security,
                             final RemoteConnectionLimiter limiter, final AttachmentStore store,
                             final int cleanupThreads, final int maxCleanupQueue,
                             final long sessionDrainTimeoutMillis) {
        if (cleanupThreads < 1 || maxCleanupQueue < 1) {
            throw new IllegalArgumentException("Attachment cleanup capacity must be positive");
        }
        if (sessionDrainTimeoutMillis < 1L) {
            throw new IllegalArgumentException("Attachment session drain timeout must be positive");
        }
        this.port = port;
        this.security = security;
        this.limiter = limiter;
        this.limits = security.limits();
        this.store = store;
        this.cleanupThreads = cleanupThreads;
        this.maxCleanupQueue = maxCleanupQueue;
        this.sessionDrainTimeoutMillis = sessionDrainTimeoutMillis;
        this.attachmentManager = new StoreAttachmentManager(store);
    }

    public AttachmentManager getAttachmentManager() {
        return attachmentManager;
    }

    /**
     * Migrates legacy attachment names in the store and ledger into the portable ASCII
     * namespace before the secure attachment server starts accepting clients.
     */
    public void migrateLegacyAttachmentNames(final Engine engine) throws IOException {
        if (engine == null) {
            throw new IOException("Engine is required for attachment name migration");
        }
        AttachmentMigration.migrate(store, engine);
    }

    int pendingCleanups() {
        return pendingCleanups.get();
    }

    static boolean hasRootRuntime(final AttachmentStore store) {
        final String key = store == null ? null : store.rootIdentity();
        if (key == null) {
            return false;
        }
        synchronized (ROOT_RUNTIME_LOCK) {
            return ROOT_RUNTIMES.containsKey(key);
        }
    }

    public boolean startServer() {
        if (security.role() != RemoteSecurityConfig.Role.SERVER) {
            logger.severe("Attachment server requires a server security context");
            return false;
        }
        if (runtime != null) {
            return true;
        }
        final String rootKey;
        try {
            store.ensureRoot();
            rootKey = store.rootIdentity();
        } catch (final IOException e) {
            logger.log(Level.SEVERE, "Unable to prepare the attachment store", e);
            return false;
        }
        final int workerCapacity = Math.max(1, limits.maxConnectionsTotal());
        final int transferCapacity = limits.maxConcurrentAttachmentTransfers();
        final int cleanupCapacity = cleanupThreads + maxCleanupQueue;
        final RootRuntime acquired = acquireRootRuntime(rootKey, workerCapacity, transferCapacity,
                cleanupCapacity);
        if (acquired == null) {
            return false;
        }
        runtime = acquired;
        transferPermits = acquired.transferPermits;
        cleanupSlots = acquired.cleanupSlots;
        workerPermits = acquired.workerPermits;

        // Acquire the per-root runtime before sweeping. If a prior stop's asynchronous sweep is
        // still running for this root, skip the duplicate startup sweep instead of overlapping
        // it or blocking startup on the same filesystem.
        final boolean runStartupSweep;
        synchronized (ROOT_RUNTIME_LOCK) {
            if (acquired.sweepRunning) {
                runStartupSweep = false;
            } else {
                acquired.sweepRunning = true;
                acquired.sweepRequested = false;
                runStartupSweep = true;
            }
        }
        if (runStartupSweep) {
            runSweepLoop(acquired, store);
        }

        scheduler = Executors.newSingleThreadScheduledExecutor(
                new DefaultDaemonThreadFactory("jGnash Attachment Scheduler"));
        cleanupExecutor = new ThreadPoolExecutor(cleanupThreads, cleanupThreads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(maxCleanupQueue),
                new DefaultDaemonThreadFactory("jGnash Attachment Cleanup"),
                new ThreadPoolExecutor.AbortPolicy());
        // Live session worker threads (which may still be blocked in filesystem work after a
        // disconnect releases its socket admission permit) are bounded independently of sockets.
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();

        final Semaphore capturedTransferPermits = acquired.transferPermits;
        final Semaphore capturedCleanupSlots = acquired.cleanupSlots;
        final Semaphore capturedWorkerPermits = acquired.workerPermits;
        final ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(final SocketChannel socketChannel) {
                        socketChannel.pipeline().addLast("tracker", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(final ChannelHandlerContext ctx) throws Exception {
                                channelGroup.add(ctx.channel());
                                super.channelActive(ctx);
                            }
                        });
                        final AttachmentServerDelegate delegate =
                                new AttachmentServerDelegate(store, limits, scheduler, cleanupExecutor,
                                        capturedTransferPermits, capturedCleanupSlots, capturedWorkerPermits);
                        RemoteNettySupport.initializeServerChannel(socketChannel, security, limiter,
                                RemoteChannel.ATTACHMENT, delegate);
                    }
                });

        try {
            final ChannelFuture future = bootstrap.bind(port);
            future.await();
            if (future.isSuccess()) {
                serverChannel = future.channel();
                logger.info("Secure attachment server started on port: " + port);
                return true;
            }
            logger.log(Level.SEVERE, "Unable to bind secure attachment server", future.cause());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        stopServer();
        return false;
    }

    public void stopServer() {
        if (serverChannel != null) {
            serverChannel.close().syncUninterruptibly();
            serverChannel = null;
        }
        channelGroup.close().syncUninterruptibly();
        for (final AttachmentServerDelegate delegate : delegates) {
            delegate.shutdown();
        }
        delegates.clear();
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            workerGroup = null;
        }
        final boolean drained = drainSessionExecutors();
        shutdownCleanupExecutor();
        final RootRuntime releasedRuntime = runtime;
        runtime = null;
        // The staging sweep can block on slow or hostile filesystems; run it asynchronously
        // while retaining the root runtime accounting until it completes so a restart cannot
        // observe a half-swept root or evict the runtime prematurely.
        scheduleStagingSweep(releasedRuntime, drained);
    }

    private void scheduleStagingSweep(final RootRuntime retainedRuntime, final boolean drained) {
        if (retainedRuntime == null) {
            logStopped(drained);
            return;
        }
        final boolean startRunner;
        synchronized (ROOT_RUNTIME_LOCK) {
            retainedRuntime.sweepHolds++;
            if (retainedRuntime.sweepRunning) {
                retainedRuntime.sweepRequested = true;
                startRunner = false;
            } else {
                retainedRuntime.sweepRunning = true;
                retainedRuntime.sweepRequested = false;
                startRunner = true;
            }
        }
        if (!startRunner) {
            logStopped(drained);
            return;
        }
        final Runnable sweep = () -> {
            try {
                runSweepLoop(retainedRuntime, store);
            } finally {
                logStopped(drained);
            }
        };
        executeAsyncSweep(sweep);
    }

    private void logStopped(final boolean drained) {
        if (drained) {
            logger.info("Secure attachment server stopped");
        } else {
            logger.warning("Secure attachment server stopped with unresolved session finalizers; "
                    + "their staging files remain protected");
        }
    }

    private static void executeAsyncSweep(final Runnable sweep) {
        try {
            OVERFLOW_CLEANUP.execute(sweep);
        } catch (final RuntimeException e) {
            try {
                Thread.ofVirtual().name("jGnash Attachment Staging Sweep").start(sweep);
            } catch (final RuntimeException fallback) {
                logger.log(Level.WARNING, "Unable to schedule attachment staging sweep", fallback);
                sweep.run();
            }
        }
    }

    private static void runSweepLoop(final RootRuntime target, final AttachmentStore sweepStore) {
        while (true) {
            try {
                sweepStore.cleanupTemporaryFiles();
            } catch (final RuntimeException e) {
                logger.log(Level.WARNING, "Attachment staging sweep failed", e);
            }
            final boolean repeat;
            final int holdsToRelease;
            synchronized (ROOT_RUNTIME_LOCK) {
                if (target.sweepRequested) {
                    target.sweepRequested = false;
                    repeat = true;
                    holdsToRelease = 0;
                } else {
                    target.sweepRunning = false;
                    repeat = false;
                    holdsToRelease = target.sweepHolds;
                    target.sweepHolds = 0;
                    target.activeServers = Math.max(0, target.activeServers - holdsToRelease);
                    if (target.activeServers == 0 && target.isIdle()) {
                        ROOT_RUNTIMES.remove(target.rootKey, target);
                    }
                }
            }
            if (!repeat) {
                return;
            }
        }
    }

    private boolean drainSessionExecutors() {
        final List<ThreadPoolExecutor> executors = new ArrayList<>(sessionExecutors);
        for (final ThreadPoolExecutor executor : executors) {
            executor.shutdown();
        }
        boolean allDrained = true;
        boolean interrupted = false;
        boolean timedOut = false;
        final long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(sessionDrainTimeoutMillis);
        for (final ThreadPoolExecutor executor : executors) {
            if (executor.isTerminated()) {
                continue;
            }
            try {
                while (!executor.isTerminated()) {
                    final long remaining = deadlineNanos - System.nanoTime();
                    if (remaining <= 0L) {
                        timedOut = true;
                        allDrained = false;
                        break;
                    }
                    if (executor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                        break;
                    }
                }
            } catch (final InterruptedException e) {
                interrupted = true;
                allDrained = false;
                break;
            }
            if (timedOut) {
                break;
            }
        }
        if (timedOut || interrupted) {
            if (timedOut) {
                logger.warning("Attachment session executors did not finish before shutdown deadline");
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
                logger.warning("Attachment session executor drain interrupted");
            }
            for (final ThreadPoolExecutor executor : executors) {
                executor.shutdownNow();
            }
        }
        return allDrained;
    }

    private void shutdownCleanupExecutor() {
        final ExecutorService current;
        final List<Runnable> deferred = new ArrayList<>();
        synchronized (cleanupShutdownLock) {
            current = cleanupExecutor;
            cleanupExecutor = null;
            if (current != null) {
                current.shutdown();
            }
            Runnable task;
            while ((task = deferredCleanups.poll()) != null) {
                deferred.add(task);
            }
        }
        for (final Runnable task : deferred) {
            submitOverflowCleanup(task);
        }
        if (current != null) {
            try {
                if (!current.awaitTermination(sessionDrainTimeoutMillis, TimeUnit.MILLISECONDS)) {
                    logger.warning("Attachment cleanup executor did not finish before shutdown deadline; "
                            + "abandoned cleanup continues asynchronously");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.warning("Attachment cleanup executor drain interrupted; "
                        + "abandoned cleanup continues asynchronously");
            }
        }
    }

    private final class TrackedSessionExecutor extends ThreadPoolExecutor {
        private final Semaphore permits;

        private TrackedSessionExecutor(final Semaphore permits) {
            super(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(MAX_QUEUED_FRAMES),
                    new DefaultDaemonThreadFactory("jGnash Attachment Session"));
            this.permits = permits;
        }

        @Override
        protected void terminated() {
            sessionExecutors.remove(this);
            permits.release();
        }
    }

    private void runCleanupTask(final Runnable task) {
        try {
            task.run();
        } catch (final RuntimeException e) {
            logger.log(Level.WARNING, "Attachment cleanup task failed", e);
        }
    }

    private void submitOverflowCleanup(final Runnable task) {
        try {
            OVERFLOW_CLEANUP.execute(task);
        } catch (final RuntimeException e) {
            try {
                Thread.ofVirtual().name("jGnash Attachment Cleanup Overflow").start(() -> {
                    try {
                        task.run();
                    } catch (final RuntimeException ex) {
                        logger.log(Level.WARNING, "Attachment cleanup task failed", ex);
                    }
                });
            } catch (final RuntimeException fallback) {
                logger.log(Level.WARNING, "Unable to schedule overflow attachment cleanup task", fallback);
            }
        }
    }

    private boolean submitCleanup(final Runnable task) {
        pendingCleanups.incrementAndGet();
        final Runnable wrapped = () -> {
            try {
                task.run();
            } finally {
                pendingCleanups.decrementAndGet();
            }
        };
        boolean defer;
        synchronized (cleanupShutdownLock) {
            final ExecutorService executor = cleanupExecutor;
            if (executor != null) {
                try {
                    executor.execute(wrapped);
                    return true;
                } catch (final RejectedExecutionException e) {
                    if (!executor.isShutdown()) {
                        deferredCleanups.add(wrapped);
                        logger.warning("Attachment cleanup queue is full; deferred cleanup retained for shutdown drain");
                        return false;
                    }
                }
            }
            // The executor is absent or already closed for submission; hand the task to the
            // overflow pool while still holding the shutdown lock so a concurrent shutdown
            // drain cannot miss a task that was deferred just as shutdown began.
            defer = true;
        }
        if (defer) {
            submitOverflowCleanup(wrapped);
        }
        return true;
    }

    private final class AttachmentServerDelegate implements RemoteServerDelegate {

        private final AttachmentStore store;
        private final RemoteLimits limits;
        private final ScheduledExecutorService scheduler;
        private final ExecutorService cleanupExecutor;
        private final Semaphore transferPermits;
        private final Semaphore cleanupSlots;
        private final Semaphore workerPermits;
        private final Map<String, ActiveUpload> uploads = new ConcurrentHashMap<>();
        private final Map<String, ActiveDownload> downloads = new ConcurrentHashMap<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final Object transferLock = new Object();
        private final AtomicInteger queuedFrames = new AtomicInteger();

        private volatile ThreadPoolExecutor executor;
        private volatile RemoteSession session;

        private AttachmentServerDelegate(final AttachmentStore store, final RemoteLimits limits,
                                         final ScheduledExecutorService scheduler,
                                         final ExecutorService cleanupExecutor,
                                         final Semaphore transferPermits, final Semaphore cleanupSlots,
                                         final Semaphore workerPermits) {
            this.store = store;
            this.limits = limits;
            this.scheduler = scheduler;
            this.cleanupExecutor = cleanupExecutor;
            this.transferPermits = transferPermits;
            this.cleanupSlots = cleanupSlots;
            this.workerPermits = workerPermits;
        }

        @Override
        public void onSessionEstablished(final RemoteSession session) {
            final Semaphore permits = workerPermits;
            if (permits == null || !permits.tryAcquire()) {
                logger.warning("Attachment session worker capacity is exhausted");
                session.failOverload("Attachment session worker capacity is exhausted");
                return;
            }
            final ThreadPoolExecutor newExecutor = new TrackedSessionExecutor(permits);
            synchronized (transferLock) {
                if (closed.get()) {
                    newExecutor.shutdownNow();
                    return;
                }
                executor = newExecutor;
                this.session = session;
                sessionExecutors.add(newExecutor);
            }
            delegates.add(this);
        }

        @Override
        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
            final ThreadPoolExecutor current;
            final int queued;
            synchronized (transferLock) {
                current = executor;
                if (current == null || closed.get()) {
                    return;
                }
                queued = queuedFrames.incrementAndGet();
                if (queued >= PAUSE_READS_THRESHOLD) {
                    session.setReadsPaused(true);
                }
                try {
                    current.execute(() -> {
                        try {
                            process(session, frame);
                        } catch (final RemoteSecurityException e) {
                            logger.warning("Invalid attachment request payload");
                            if (session.isOpen()) {
                                session.failProtocol("Invalid attachment request payload");
                            }
                        } catch (final RuntimeException e) {
                            logger.log(Level.FINE, "Attachment request failed", e);
                            if (session.isOpen()) {
                                session.failProtocol("Attachment request failed");
                            }
                        } finally {
                            if (queuedFrames.decrementAndGet() <= RESUME_READS_THRESHOLD) {
                                session.setReadsPaused(false);
                            }
                        }
                    });
                    return;
                } catch (final RejectedExecutionException e) {
                    queuedFrames.decrementAndGet();
                }
            }
            if (session.isOpen()) {
                session.failOverload("Too many pending attachment requests");
            }
        }

        private void process(final RemoteSession session, final RemoteFrame frame) throws RemoteSecurityException {
            session.requireCapability(jgnash.engine.remote.RemoteCapability.ATTACHMENT);
            final String text = RemoteProtocol.decodeUtf8(frame.payload(), limits.maxMessageBytes());
            switch (frame.opcode()) {
                case RemoteOpcodes.ATTACH_UPLOAD_BEGIN -> handleUploadBegin(session, text);
                case RemoteOpcodes.ATTACH_UPLOAD_CHUNK -> handleUploadChunk(session, text);
                case RemoteOpcodes.ATTACH_UPLOAD_END -> handleUploadEnd(session, text);
                case RemoteOpcodes.ATTACH_DOWNLOAD -> handleDownload(session, text);
                case RemoteOpcodes.ATTACH_DELETE -> handleDelete(session, text);
                default -> session.failProtocol("Unexpected attachment opcode");
            }
        }

        private boolean tryAcquireCleanupSlot() {
            return cleanupSlots.tryAcquire();
        }

        private void releaseCleanupSlot() {
            cleanupSlots.release();
        }

        private void handleUploadBegin(final RemoteSession session, final String text) throws RemoteSecurityException {
            final String[] fields = RemoteProtocol.strictFields(text, 3);
            final String requestId = fields[0];
            RemoteProtocol.validateRequestId(requestId);
            final String name = RemoteProtocol.decodeBase64Url(fields[1], limits.maxAttachmentPathBytes());
            final long size;
            try {
                size = Long.parseLong(fields[2]);
            } catch (final NumberFormatException e) {
                throw new RemoteSecurityException("Invalid attachment size", e);
            }
            if (size < 0 || size > limits.maxAttachmentBytes()) {
                send(session, RemoteOpcodes.ATTACH_UPLOAD_ERROR, requestId + " " + TOO_LARGE);
                return;
            }
            if (!transferPermits.tryAcquire()) {
                send(session, RemoteOpcodes.ATTACH_UPLOAD_ERROR, requestId + " " + BUSY);
                return;
            }
            if (!tryAcquireCleanupSlot()) {
                transferPermits.release();
                send(session, RemoteOpcodes.ATTACH_UPLOAD_ERROR, requestId + " " + BUSY);
                return;
            }
            AttachmentStore.UploadHandle handle = null;
            boolean registered = false;
            try {
                try {
                    handle = store.openUpload(name, size);
                } catch (final IOException e) {
                    final String code = e.getMessage() != null && e.getMessage().contains("already in progress")
                            ? BUSY : INVALID;
                    send(session, RemoteOpcodes.ATTACH_UPLOAD_ERROR, requestId + " " + code);
                    return;
                }
                final String transferId = RemoteProtocol.newToken();
                final ActiveUpload active = new ActiveUpload(transferId, handle, name);
                synchronized (transferLock) {
                    if (closed.get() || !session.isOpen()) {
                        return;
                    }
                    uploads.put(transferId, active);
                    try {
                        active.deadline = scheduler.schedule(() -> timeoutUpload(session, active),
                                limits.attachmentTransferTimeoutMillis(), TimeUnit.MILLISECONDS);
                        registered = true;
                    } catch (final RejectedExecutionException e) {
                        uploads.remove(transferId, active);
                        return;
                    }
                }
                try {
                    send(session, RemoteOpcodes.ATTACH_UPLOAD_READY, requestId + " " + transferId);
                } catch (final RemoteSecurityException e) {
                    if (tryAbortUpload(active)) {
                        completeUpload(session, active, false, false);
                    }
                    throw e;
                }
            } finally {
                if (!registered) {
                    transferPermits.release();
                    if (handle != null) {
                        abortUploadHandle(handle, this::releaseCleanupSlot);
                    } else {
                        releaseCleanupSlot();
                    }
                }
            }
        }

        private void handleUploadChunk(final RemoteSession session, final String text) throws RemoteSecurityException {
            final String[] fields = RemoteProtocol.strictFields(text, 2);
            final String transferId = fields[0];
            RemoteProtocol.validateToken(transferId);
            final byte[] chunk;
            try {
                chunk = Base64.getDecoder().decode(fields[1]);
            } catch (final IllegalArgumentException e) {
                throw new RemoteSecurityException("Invalid attachment chunk encoding", e);
            }
            if (chunk.length == 0 || chunk.length > RemoteProtocol.ATTACHMENT_CHUNK_SIZE) {
                throw new RemoteSecurityException("Attachment chunk size is invalid");
            }
            final ActiveUpload active = uploads.get(transferId);
            if (active == null) {
                return;
            }
            if (active.state.get() != UPLOAD_ACTIVE) {
                return;
            }
            boolean failed = false;
            try {
                active.handle.write(chunk);
            } catch (final IOException e) {
                failed = true;
            }
            if (failed && tryAbortUpload(active)) {
                completeUpload(session, active, false, true);
            }
        }

        private void handleUploadEnd(final RemoteSession session, final String text) throws RemoteSecurityException {
            final String transferId = text;
            RemoteProtocol.validateToken(transferId);
            final ActiveUpload active = uploads.get(transferId);
            if (active == null) {
                return;
            }
            if (!active.state.compareAndSet(UPLOAD_ACTIVE, UPLOAD_FINALIZING)) {
                return;
            }
            boolean success = false;
            try {
                active.handle.finish(() -> {
                    // Commit boundary: the deadline covers staging and pre-commit finalization and
                    // ends here, immediately before the atomic rename. Release admission at commit.
                    if (active.state.compareAndSet(UPLOAD_FINALIZING, UPLOAD_COMMITTED)) {
                        cancelDeadline(active.deadline);
                        active.releasePermit();
                        return true;
                    }
                    return false;
                });
                success = true;
            } catch (final IOException | RuntimeException e) {
                active.state.compareAndSet(UPLOAD_FINALIZING, UPLOAD_ABORTED);
            } finally {
                completeUpload(session, active, success, true);
            }
        }

        private void handleDownload(final RemoteSession session, final String text) throws RemoteSecurityException {
            final String[] fields = RemoteProtocol.strictFields(text, 2);
            final String requestId = fields[0];
            RemoteProtocol.validateRequestId(requestId);
            final String name = RemoteProtocol.decodeBase64Url(fields[1], limits.maxAttachmentPathBytes());
            if (!transferPermits.tryAcquire()) {
                send(session, RemoteOpcodes.ATTACH_DOWNLOAD_ERROR, requestId + " " + BUSY);
                return;
            }
            if (!tryAcquireCleanupSlot()) {
                transferPermits.release();
                send(session, RemoteOpcodes.ATTACH_DOWNLOAD_ERROR, requestId + " " + BUSY);
                return;
            }
            final AttachmentStore.DownloadHandle handle;
            try {
                handle = store.openDownload(name);
            } catch (final IOException e) {
                transferPermits.release();
                releaseCleanupSlot();
                final String code = e.getMessage() != null
                        && (e.getMessage().contains("maximum") || e.getMessage().contains("regular")
                        || e.getMessage().contains("symbolic") || e.getMessage().contains("No such"))
                        ? (e.getMessage().contains("maximum") ? TOO_LARGE : INVALID) : NOT_FOUND;
                send(session, RemoteOpcodes.ATTACH_DOWNLOAD_ERROR, requestId + " " + code);
                return;
            }
            final ActiveDownload active = new ActiveDownload(requestId, handle);
            synchronized (transferLock) {
                if (closed.get() || !session.isOpen()) {
                    handle.close();
                    active.releasePermit();
                    active.releaseCleanupSlot();
                    return;
                }
                downloads.put(requestId, active);
                try {
                    active.deadline = scheduler.schedule(() -> timeoutDownload(session, active),
                            limits.attachmentTransferTimeoutMillis(), TimeUnit.MILLISECONDS);
                } catch (final RejectedExecutionException e) {
                    downloads.remove(requestId, active);
                    handle.close();
                    active.releasePermit();
                    active.releaseCleanupSlot();
                    return;
                }
            }
            try {
                if (!sendDownloadFrame(session, RemoteOpcodes.ATTACH_DOWNLOAD_BEGIN,
                        requestId + " " + handle.size(), active)) {
                    throw new IOException("Attachment download aborted");
                }
                final byte[] buffer = new byte[RemoteProtocol.ATTACHMENT_CHUNK_SIZE];
                long sent = 0;
                int read;
                final InputStream inputStream = handle.inputStream();
                while ((read = inputStream.read(buffer)) >= 0) {
                    if (active.timedOut.get() || closed.get() || !session.isOpen()) {
                        throw new IOException("Attachment download aborted");
                    }
                    if (read > 0) {
                        sent += read;
                        if (sent > handle.size()) {
                            throw new IOException("Attachment download size mismatch");
                        }
                        final String encoded = Base64.getEncoder().encodeToString(Arrays.copyOf(buffer, read));
                        if (!sendDownloadFrame(session, RemoteOpcodes.ATTACH_DOWNLOAD_CHUNK,
                                requestId + " " + encoded, active)) {
                            throw new IOException("Attachment download aborted");
                        }
                    }
                }
                if (sent != handle.size()) {
                    throw new IOException("Attachment download size mismatch");
                }
                if (!sendDownloadFrame(session, RemoteOpcodes.ATTACH_DOWNLOAD_END, requestId, active)) {
                    throw new IOException("Attachment download aborted");
                }
                completeDownload(session, active, true, true);
            } catch (final IOException | RemoteSecurityException e) {
                completeDownload(session, active, false, true);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                completeDownload(session, active, false, true);
            }
        }

        private boolean sendDownloadFrame(final RemoteSession session, final String opcode, final String text,
                                          final ActiveDownload active)
                throws RemoteSecurityException, InterruptedException {
            final RemoteSession.FlowWriteResult result = session.sendFlowControlled(opcode,
                    RemoteProtocol.payloadUtf8(text), limits.attachmentTransferTimeoutMillis(),
                    () -> active.timedOut.get() || closed.get() || !session.isOpen());
            if (result == RemoteSession.FlowWriteResult.INDETERMINATE) {
                if (session.isOpen()) {
                    session.close();
                }
                return false;
            }
            return result == RemoteSession.FlowWriteResult.COMMITTED;
        }

        private void handleDelete(final RemoteSession session, final String text) throws RemoteSecurityException {
            final String[] fields = RemoteProtocol.strictFields(text, 2);
            final String requestId = fields[0];
            RemoteProtocol.validateRequestId(requestId);
            final String name = RemoteProtocol.decodeBase64Url(fields[1], limits.maxAttachmentPathBytes());
            try {
                final boolean deleted = store.delete(name);
                send(session, RemoteOpcodes.ATTACH_DELETE_DONE, requestId + " " + (deleted ? OK : ERROR));
            } catch (final IOException e) {
                sendSafe(session, RemoteOpcodes.ATTACH_DELETE_DONE, requestId + " " + ERROR);
            }
        }

        private void timeoutUpload(final RemoteSession session, final ActiveUpload active) {
            if (tryAbortUpload(active)) {
                completeUpload(session, active, false, true);
            }
        }

        private boolean tryAbortUpload(final ActiveUpload active) {
            while (true) {
                final int current = active.state.get();
                if (current == UPLOAD_ABORTED || current == UPLOAD_COMMITTED) {
                    return false;
                }
                if (active.state.compareAndSet(current, UPLOAD_ABORTED)) {
                    return true;
                }
            }
        }

        private void timeoutDownload(final RemoteSession session, final ActiveDownload active) {
            if (active.timedOut.compareAndSet(false, true)) {
                completeDownload(session, active, false, true);
            }
        }

        private void completeDownload(final RemoteSession session, final ActiveDownload active,
                                      final boolean success, final boolean notify) {
            if (!active.completed.compareAndSet(false, true)) {
                return;
            }
            downloads.remove(active.requestId, active);
            cancelDeadline(active.deadline);
            active.releasePermit();
            submitCleanup(() -> {
                try {
                    active.handle.close();
                } catch (final RuntimeException ignored) {
                    // ignore close failure
                } finally {
                    active.releaseCleanupSlot();
                }
            });
            if (!success && notify) {
                sendSafe(session, RemoteOpcodes.ATTACH_DOWNLOAD_ERROR,
                        active.requestId + " " + (active.timedOut.get() ? TIMEOUT : INVALID));
            }
        }

        private void completeUpload(final RemoteSession session, final ActiveUpload active,
                                    final boolean success, final boolean notify) {
            if (!active.completed.compareAndSet(false, true)) {
                return;
            }
            uploads.remove(active.transferId, active);
            cancelDeadline(active.deadline);
            active.releasePermit();
            if (!success) {
                abortUploadHandle(active.handle, active::releaseCleanupSlot);
            } else {
                active.releaseCleanupSlot();
            }
            if (notify) {
                sendSafe(session, RemoteOpcodes.ATTACH_UPLOAD_DONE,
                        active.transferId + " " + (success ? OK : ERROR));
            }
        }

        private void abortUploadHandle(final AttachmentStore.UploadHandle handle, final Runnable onDone) {
            submitCleanup(() -> {
                try {
                    handle.abort();
                } catch (final RuntimeException ignored) {
                    // ignore cleanup failure
                } finally {
                    if (onDone != null) {
                        onDone.run();
                    }
                }
            });
        }

        private void send(final RemoteSession session, final String opcode, final String text)
                throws RemoteSecurityException {
            session.send(opcode, RemoteProtocol.payloadUtf8(text));
        }

        private void sendSafe(final RemoteSession session, final String opcode, final String text) {
            if (session.isOpen()) {
                try {
                    send(session, opcode, text);
                } catch (final RemoteSecurityException ignored) {
                    // connection closed
                }
            }
        }

        private void cancelDeadline(final ScheduledFuture<?> deadline) {
            if (deadline != null) {
                deadline.cancel(false);
            }
        }

        @Override
        public void onClosed(final RemoteSession session) {
            shutdown();
        }

        void shutdown() {
            final List<ActiveUpload> activeUploads;
            final List<ActiveDownload> activeDownloads;
            synchronized (transferLock) {
                if (!closed.compareAndSet(false, true)) {
                    return;
                }
                activeUploads = new ArrayList<>(uploads.values());
                uploads.clear();
                activeDownloads = new ArrayList<>(downloads.values());
                downloads.clear();
                final ExecutorService current = executor;
                executor = null;
                if (current instanceof ThreadPoolExecutor pool) {
                    pool.getQueue().clear();
                    pool.shutdown();
                } else if (current != null) {
                    current.shutdown();
                }
            }
            final RemoteSession currentSession = session;
            for (final ActiveUpload active : activeUploads) {
                cancelDeadline(active.deadline);
                if (tryAbortUpload(active)) {
                    completeUpload(currentSession, active, false, false);
                } else if (active.state.get() == UPLOAD_ABORTED) {
                    completeUpload(currentSession, active, false, false);
                }
            }
            for (final ActiveDownload active : activeDownloads) {
                active.timedOut.set(true);
                completeDownload(currentSession, active, false, false);
            }
            delegates.remove(this);
        }

        private abstract class ActiveTransfer {
            private final AtomicBoolean permitReleased = new AtomicBoolean(false);
            private final AtomicBoolean cleanupSlotReleased = new AtomicBoolean(false);
            volatile ScheduledFuture<?> deadline;

            void releasePermit() {
                if (permitReleased.compareAndSet(false, true)) {
                    transferPermits.release();
                }
            }

            void releaseCleanupSlot() {
                if (cleanupSlotReleased.compareAndSet(false, true)) {
                    AttachmentServerDelegate.this.releaseCleanupSlot();
                }
            }
        }

        private final class ActiveUpload extends ActiveTransfer {
            private final String transferId;
            private final AttachmentStore.UploadHandle handle;
            private final String name;
            private final AtomicInteger state = new AtomicInteger(UPLOAD_ACTIVE);
            private final AtomicBoolean completed = new AtomicBoolean(false);

            private ActiveUpload(final String transferId, final AttachmentStore.UploadHandle handle,
                                 final String name) {
                this.transferId = transferId;
                this.handle = handle;
                this.name = name;
            }
        }

        private final class ActiveDownload extends ActiveTransfer {
            private final String requestId;
            private final AttachmentStore.DownloadHandle handle;
            private final AtomicBoolean timedOut = new AtomicBoolean(false);
            private final AtomicBoolean completed = new AtomicBoolean(false);

            private ActiveDownload(final String requestId, final AttachmentStore.DownloadHandle handle) {
                this.requestId = requestId;
                this.handle = handle;
            }
        }
    }
}
