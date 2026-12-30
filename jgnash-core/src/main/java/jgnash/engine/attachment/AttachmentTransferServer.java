package jgnash.engine.attachment;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import io.netty.bootstrap.ServerBootstrap;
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

    private final int port;
    private final AttachmentStore store;
    private final RemoteSecurityContext security;
    private final RemoteConnectionLimiter limiter;
    private final RemoteLimits limits;
    private final AttachmentManager attachmentManager;
    private final ChannelGroup channelGroup = new DefaultChannelGroup("attachment-server", GlobalEventExecutor.INSTANCE);
    private final Set<AttachmentServerDelegate> delegates = ConcurrentHashMap.newKeySet();

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private ScheduledExecutorService scheduler;
    private Semaphore transferPermits;

    public AttachmentTransferServer(final int port, final Path attachmentPath,
                                    final RemoteSecurityContext security) {
        this(port, attachmentPath, security, new RemoteConnectionLimiter(security.limits()));
    }

    public AttachmentTransferServer(final int port, final Path attachmentPath,
                                    final RemoteSecurityContext security,
                                    final RemoteConnectionLimiter limiter) {
        this.port = port;
        this.security = security;
        this.limiter = limiter;
        this.limits = security.limits();
        this.store = new AttachmentStore(attachmentPath, limits);
        this.attachmentManager = new StoreAttachmentManager(store);
    }

    public AttachmentManager getAttachmentManager() {
        return attachmentManager;
    }

    public boolean startServer() {
        if (security.role() != RemoteSecurityConfig.Role.SERVER) {
            logger.severe("Attachment server requires a server security context");
            return false;
        }
        try {
            store.ensureRoot();
            store.cleanupTemporaryFiles();
        } catch (final IOException e) {
            logger.log(Level.SEVERE, "Unable to prepare the attachment store", e);
            return false;
        }

        scheduler = Executors.newSingleThreadScheduledExecutor(
                new DefaultDaemonThreadFactory("jGnash Attachment Scheduler"));
        transferPermits = new Semaphore(limits.maxConcurrentAttachmentTransfers());
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();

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
                                new AttachmentServerDelegate(store, limits, scheduler, transferPermits);
                        delegates.add(delegate);
                        RemoteNettySupport.initializeServerChannel(socketChannel, security, limiter,
                                RemoteChannel.ATTACHMENT, delegate);
                    }
                });

        try {
            final ChannelFuture future = bootstrap.bind(port).sync();
            if (future.isDone() && future.isSuccess()) {
                logger.info("Secure attachment server started on port: " + port);
                return true;
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            stopServer();
        } catch (final RuntimeException e) {
            logger.log(Level.SEVERE, "Unable to start secure attachment server", e);
            stopServer();
        }
        return false;
    }

    public void stopServer() {
        channelGroup.close().syncUninterruptibly();
        for (final AttachmentServerDelegate delegate : delegates) {
            delegate.shutdown();
        }
        delegates.clear();
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        store.cleanupTemporaryFiles();
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            workerGroup = null;
        }
        logger.info("Secure attachment server stopped");
    }

    private final class AttachmentServerDelegate implements RemoteServerDelegate {

        private final AttachmentStore store;
        private final RemoteLimits limits;
        private final ScheduledExecutorService scheduler;
        private final Semaphore transferPermits;
        private final Map<String, ActiveUpload> uploads = new ConcurrentHashMap<>();
        private final Map<String, ActiveDownload> downloads = new ConcurrentHashMap<>();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private volatile ExecutorService executor;

        private AttachmentServerDelegate(final AttachmentStore store, final RemoteLimits limits,
                                         final ScheduledExecutorService scheduler,
                                         final Semaphore transferPermits) {
            this.store = store;
            this.limits = limits;
            this.scheduler = scheduler;
            this.transferPermits = transferPermits;
        }

        @Override
        public void onSessionEstablished(final RemoteSession session) {
            executor = Executors.newSingleThreadExecutor(
                    new DefaultDaemonThreadFactory("jGnash Attachment Session"));
        }

        @Override
        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
            final ExecutorService current = executor;
            if (current == null || closed.get()) {
                return;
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
                    }
                });
            } catch (final RejectedExecutionException ignored) {
                // session is closing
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
            final AttachmentStore.UploadHandle handle;
            try {
                handle = store.openUpload(name, size);
            } catch (final IOException e) {
                transferPermits.release();
                final String code = e.getMessage() != null && e.getMessage().contains("already in progress")
                        ? BUSY : INVALID;
                send(session, RemoteOpcodes.ATTACH_UPLOAD_ERROR, requestId + " " + code);
                return;
            }
            final String transferId = RemoteProtocol.newToken();
            final ActiveUpload active = new ActiveUpload(transferId, handle, name);
            uploads.put(transferId, active);
            active.deadline = scheduler.schedule(
                    () -> runOnSessionExecutor(() -> timeoutUpload(session, transferId)),
                    limits.attachmentTransferTimeoutMillis(), TimeUnit.MILLISECONDS);
            send(session, RemoteOpcodes.ATTACH_UPLOAD_READY, requestId + " " + transferId);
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
            if (active.timedOut.get()) {
                abortUpload(session, active, true, TIMEOUT);
                return;
            }
            try {
                active.handle.write(chunk);
            } catch (final IOException e) {
                abortUpload(session, active, true, INVALID);
            }
        }

        private void handleUploadEnd(final RemoteSession session, final String text) throws RemoteSecurityException {
            final String transferId = text;
            RemoteProtocol.validateToken(transferId);
            final ActiveUpload active = uploads.get(transferId);
            if (active == null) {
                return;
            }
            uploads.remove(transferId, active);
            cancelDeadline(active.deadline);
            final boolean sendFailure = true;
            if (active.timedOut.get()) {
                active.releasePermit();
                active.handle.abort();
                sendSafe(session, RemoteOpcodes.ATTACH_UPLOAD_DONE, transferId + " " + ERROR);
                return;
            }
            try {
                active.handle.finish();
                active.releasePermit();
                send(session, RemoteOpcodes.ATTACH_UPLOAD_DONE, transferId + " " + OK);
            } catch (final IOException e) {
                active.handle.abort();
                active.releasePermit();
                if (sendFailure) {
                    sendSafe(session, RemoteOpcodes.ATTACH_UPLOAD_DONE, transferId + " " + ERROR);
                }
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
            final AttachmentStore.DownloadHandle handle;
            try {
                handle = store.openDownload(name);
            } catch (final IOException e) {
                transferPermits.release();
                final String code = e.getMessage() != null
                        && (e.getMessage().contains("maximum") || e.getMessage().contains("regular")
                        || e.getMessage().contains("symbolic") || e.getMessage().contains("No such"))
                        ? (e.getMessage().contains("maximum") ? TOO_LARGE : INVALID) : NOT_FOUND;
                send(session, RemoteOpcodes.ATTACH_DOWNLOAD_ERROR, requestId + " " + code);
                return;
            }
            final ActiveDownload active = new ActiveDownload(requestId, handle);
            downloads.put(requestId, active);
            active.deadline = scheduler.schedule(() -> timeoutDownload(active),
                    limits.attachmentTransferTimeoutMillis(), TimeUnit.MILLISECONDS);
            boolean error = false;
            try {
                send(session, RemoteOpcodes.ATTACH_DOWNLOAD_BEGIN, requestId + " " + handle.size());
                final byte[] buffer = new byte[RemoteProtocol.ATTACHMENT_CHUNK_SIZE];
                long sent = 0;
                int read;
                final InputStream inputStream = handle.inputStream();
                while ((read = inputStream.read(buffer)) >= 0) {
                    if (active.timedOut.get() || closed.get() || !session.isOpen()) {
                        throw new IOException("Attachment download aborted");
                    }
                    if (read > 0) {
                        final String encoded = Base64.getEncoder().encodeToString(Arrays.copyOf(buffer, read));
                        send(session, RemoteOpcodes.ATTACH_DOWNLOAD_CHUNK, requestId + " " + encoded);
                        sent += read;
                        if (sent > handle.size()) {
                            throw new IOException("Attachment download size mismatch");
                        }
                    }
                }
                if (sent != handle.size()) {
                    throw new IOException("Attachment download size mismatch");
                }
                send(session, RemoteOpcodes.ATTACH_DOWNLOAD_END, requestId);
            } catch (final IOException | RemoteSecurityException e) {
                error = true;
                if (session.isOpen()) {
                    sendSafe(session, RemoteOpcodes.ATTACH_DOWNLOAD_ERROR,
                            requestId + " " + (active.timedOut.get() ? TIMEOUT : INVALID));
                }
            } finally {
                downloads.remove(requestId, active);
                cancelDeadline(active.deadline);
                handle.close();
                active.releasePermit();
            }
            if (error) {
                logger.log(Level.FINE, "Attachment download failed for request " + requestId);
            }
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

        private void timeoutUpload(final RemoteSession session, final String transferId) {
            final ActiveUpload active = uploads.get(transferId);
            if (active != null && active.timedOut.compareAndSet(false, true)) {
                abortUpload(session, active, true, TIMEOUT);
            }
        }

        private void timeoutDownload(final ActiveDownload active) {
            if (active.timedOut.compareAndSet(false, true)) {
                try {
                    active.handle.close();
                } catch (final RuntimeException ignored) {
                    // ignore
                }
            }
        }

        private void abortUpload(final RemoteSession session, final ActiveUpload active,
                                 final boolean notify, final String code) {
            uploads.remove(active.transferId, active);
            cancelDeadline(active.deadline);
            active.handle.abort();
            active.releasePermit();
            if (notify) {
                sendSafe(session, RemoteOpcodes.ATTACH_UPLOAD_DONE, active.transferId + " " + ERROR);
            }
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

        private void runOnSessionExecutor(final Runnable task) {
            final ExecutorService current = executor;
            if (current != null) {
                try {
                    current.execute(task);
                } catch (final RejectedExecutionException ignored) {
                    // closed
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
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            for (final ActiveUpload active : uploads.values()) {
                uploads.remove(active.transferId, active);
                cancelDeadline(active.deadline);
                active.handle.abort();
                active.releasePermit();
            }
            for (final ActiveDownload active : downloads.values()) {
                downloads.remove(active.requestId, active);
                cancelDeadline(active.deadline);
                active.handle.close();
                active.releasePermit();
            }
            final ExecutorService current = executor;
            executor = null;
            if (current != null) {
                current.shutdownNow();
            }
            delegates.remove(this);
        }

        private abstract class ActiveTransfer {
            private final AtomicBoolean permitReleased = new AtomicBoolean(false);
            volatile ScheduledFuture<?> deadline;

            void releasePermit() {
                if (permitReleased.compareAndSet(false, true)) {
                    transferPermits.release();
                }
            }
        }

        private final class ActiveUpload extends ActiveTransfer {
            private final String transferId;
            private final AttachmentStore.UploadHandle handle;
            private final String name;
            private final AtomicBoolean timedOut = new AtomicBoolean(false);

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

            private ActiveDownload(final String requestId, final AttachmentStore.DownloadHandle handle) {
                this.requestId = requestId;
                this.handle = handle;
            }
        }
    }
}
