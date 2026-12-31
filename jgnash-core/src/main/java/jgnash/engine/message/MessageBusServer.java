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
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package jgnash.engine.message;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import jgnash.engine.DataStoreType;
import jgnash.engine.remote.RemoteCapability;
import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteConnectionLimiter;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteMessageXmlValidator;
import jgnash.engine.remote.RemoteNettySupport;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteProtocol;
import jgnash.engine.remote.RemoteSecurityConfig;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.engine.remote.RemoteServerDelegate;
import jgnash.engine.remote.RemoteSession;
import jgnash.util.DefaultDaemonThreadFactory;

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
 * Secure message bus server for remote connections.
 *
 * <p>Requires TLS 1.3 mutual authentication and the {@code BUS} capability. Clients may only
 * publish validated message XML or request authenticated shutdown; database metadata is
 * server-only, broadcast messages carry the server-authenticated origin session id.
 *
 * @author Craig Cavanaugh
 */
public class MessageBusServer {

    private static final Logger logger = Logger.getLogger(MessageBusServer.class.getName());

    private static final int MAX_PENDING_MESSAGES = 256;

    private final int port;
    private final RemoteSecurityContext security;
    private final RemoteConnectionLimiter limiter;
    private final RemoteLimits limits;
    private final Semaphore shutdownAcknowledgements;

    private final Set<LocalServerListener> listeners = ConcurrentHashMap.newKeySet();
    private final Map<String, RemoteSession> sessions = new ConcurrentHashMap<>();
    private final Map<RemoteSession, SessionState> sessionStates = new ConcurrentHashMap<>();
    private final ChannelGroup channelGroup = new DefaultChannelGroup("message-bus-server",
            GlobalEventExecutor.INSTANCE);
    private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);

    private volatile String dataBasePath = "";
    private volatile String dataStoreType = "";
    private volatile Runnable shutdownHandler;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;
    private ExecutorService executorService;
    private volatile boolean started;

    static {
        logger.setLevel(Level.INFO);
    }

    public MessageBusServer(final int port, final RemoteSecurityContext security) {
        this(port, security, new RemoteConnectionLimiter(security.limits()));
    }

    public MessageBusServer(final int port, final RemoteSecurityContext security,
                            final RemoteConnectionLimiter limiter) {
        this.port = port;
        this.security = Objects.requireNonNull(security, "security");
        this.limiter = Objects.requireNonNull(limiter, "limiter");
        this.limits = security.limits();
        this.shutdownAcknowledgements = new Semaphore(Math.max(1, limits.maxConnectionsTotal()));
        this.executorService = newServerExecutor();
    }

    private static ExecutorService newServerExecutor() {
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(MAX_PENDING_MESSAGES),
                new DefaultDaemonThreadFactory("MessageBus Server"),
                (runnable, executor) -> {
                    throw new RejectedExecutionException("Message bus server queue is full");
                });
    }

    public synchronized boolean startServer(final DataStoreType dataStoreType, final String dataBasePath) {
        if (started) {
            return true;
        }
        if (security.role() != RemoteSecurityConfig.Role.SERVER) {
            logger.severe("Message bus server requires a server security context");
            return false;
        }
        if (dataStoreType == null || dataBasePath == null) {
            logger.severe("Message bus server requires database metadata");
            return false;
        }

        logger.info("Starting secure message bus server on port: " + port);
        this.dataBasePath = dataBasePath;
        this.dataStoreType = dataStoreType.name();
        this.shutdownRequested.set(false);

        if (executorService == null) {
            executorService = newServerExecutor();
        }
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup();
        final MessageBusServerDelegate delegate = new MessageBusServerDelegate();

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
                                RemoteChannel.BUS, delegate);
                    }
                });

        try {
            final ChannelFuture future = bootstrap.bind(port);
            future.await();
            if (future.isSuccess()) {
                serverChannel = future.channel();
                started = true;
                logger.info("Secure message bus server started successfully");
                return true;
            }
            logger.log(Level.SEVERE, "Unable to bind the secure message bus server", future.cause());
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.log(Level.SEVERE, "Interrupted starting the secure message bus server", e);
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
        for (final RemoteSession session : sessions.values()) {
            session.close();
        }
        sessions.clear();
        synchronized (sessionStates) {
            sessionStates.clear();
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            workerGroup = null;
        }
        if (executorService != null) {
            executorService.shutdownNow();
            executorService = null;
        }
        listeners.clear();
        logger.info("MessageBusServer Stopped");
    }

    public void setShutdownHandler(final Runnable shutdownHandler) {
        this.shutdownHandler = shutdownHandler;
    }

    public void addLocalListener(final LocalServerListener listener) {
        listeners.add(listener);
    }

    public void removeLocalListener(final LocalServerListener listener) {
        listeners.remove(listener);
    }

    private void broadcast(final String opcode, final byte[] payload) {
        for (final RemoteSession session : sessions.values()) {
            if (!session.isOpen()) {
                continue;
            }
            try {
                session.send(opcode, payload);
            } catch (final RemoteSecurityException e) {
                logger.log(Level.FINE, "Unable to broadcast bus message", e);
            }
        }
    }

    private static final class SessionState {
        private final RemoteSession session;
        private final AtomicBoolean terminated = new AtomicBoolean();

        private SessionState(final RemoteSession session) {
            this.session = session;
        }
    }

    private final class MessageBusServerDelegate implements RemoteServerDelegate {

        @Override
        public void onSessionEstablished(final RemoteSession session) {
            final SessionState state = new SessionState(session);
            synchronized (sessionStates) {
                sessionStates.put(session, state);
            }
            sessions.put(session.getSessionId(), session);
            logger.log(Level.INFO, "Remote message bus connection from: {0} principal: {1}",
                    new Object[]{session.getRemoteAddress(), session.getPrincipal()});
            try {
                session.send(RemoteOpcodes.BUS_DATABASE, RemoteProtocol.payloadUtf8(dataBasePath));
                session.send(RemoteOpcodes.BUS_TYPE, RemoteProtocol.payloadUtf8(dataStoreType));
            } catch (final RemoteSecurityException e) {
                failSession(state, e.getMessage());
            }
        }

        @Override
        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
            processFrame(session, frame);
        }

        @Override
        public void onClosed(final RemoteSession session) {
            sessionClosed(session);
        }
    }

    void sessionClosed(final RemoteSession session) {
        synchronized (sessionStates) {
            final SessionState state = sessionStates.remove(session);
            if (state != null) {
                state.terminated.set(true);
            }
        }
        sessions.remove(session.getSessionId(), session);
    }

    int trackedSessionStates() {
        return sessionStates.size();
    }

    private void markTerminated(final SessionState state) {
        state.terminated.set(true);
    }

    private boolean isTerminated(final SessionState state) {
        return state.terminated.get() || !state.session.isOpen();
    }

    private void failSession(final SessionState state, final String reason) {
        markTerminated(state);
        state.session.failProtocol(reason);
    }

    private void enqueue(final SessionState state, final Runnable task) {
        final ExecutorService executor = executorService;
        if (executor == null || isTerminated(state)) {
            return;
        }
        try {
            executor.execute(() -> {
                if (isTerminated(state)) {
                    return;
                }
                task.run();
            });
        } catch (final RejectedExecutionException e) {
            markTerminated(state);
            state.session.failOverload("Message bus server is overloaded");
        }
    }

    void processFrame(final RemoteSession session, final RemoteFrame frame) {
        final SessionState state;
        synchronized (sessionStates) {
            SessionState current = sessionStates.get(session);
            if (current == null) {
                if (!session.isOpen()) {
                    return;
                }
                current = new SessionState(session);
                sessionStates.put(session, current);
            }
            state = current;
        }
        try {
            session.requireCapability(RemoteCapability.BUS);
            if (RemoteOpcodes.isHeartbeat(frame.opcode())) {
                return;
            }
            switch (frame.opcode()) {
                case RemoteOpcodes.BUS_MESSAGE -> handleMessage(state, frame);
                case RemoteOpcodes.BUS_SHUTDOWN -> handleShutdown(state);
                default -> throw new RemoteSecurityException("Unsupported message bus opcode");
            }
        } catch (final RemoteSecurityException e) {
            failSession(state, e.getMessage());
        } catch (final RuntimeException e) {
            failSession(state, "Malformed message bus request");
        }
    }

    private void handleMessage(final SessionState state, final RemoteFrame frame) {
        if (isTerminated(state)) {
            return;
        }
        final byte[] payload = frame.payload().clone();
        enqueue(state, () -> processBroadcast(state, payload));
    }

    private void processBroadcast(final SessionState state, final byte[] payload) {
        if (isTerminated(state)) {
            return;
        }
        final RemoteSession session = state.session;
        try {
            final String xml = RemoteProtocol.decodeUtf8(payload, limits.maxMessageBytes());
            RemoteMessageXmlValidator.parseMessageXml(xml, limits.maxMessageBytes());
            final byte[] broadcastPayload =
                    RemoteProtocol.payloadUtf8(session.getSessionId() + ' ' + xml);
            if (broadcastPayload.length > limits.maxMessageBytes()) {
                throw new RemoteSecurityException("Message bus payload exceeds the broadcast maximum");
            }
            broadcast(RemoteOpcodes.BUS_MESSAGE, broadcastPayload);
            for (final LocalServerListener listener : listeners) {
                listener.messagePosted(xml);
            }
            logger.log(Level.FINE, "Broadcast secure message from session {0}", session.getSessionId());
        } catch (final RemoteSecurityException e) {
            failSession(state, e.getMessage());
        } catch (final RuntimeException e) {
            failSession(state, "Malformed message bus request");
        }
    }

    private void handleShutdown(final SessionState state) {
        if (isTerminated(state)) {
            return;
        }
        // Preserve per-session ordering: shutdown acknowledgement and shutdown side effects
        // must be processed after all previously queued messages from this session, and must
        // be discarded if any earlier queued work terminated the session.
        enqueue(state, () -> processShutdown(state));
    }

    private void processShutdown(final SessionState state) {
        if (isTerminated(state)) {
            return;
        }
        final RemoteSession session = state.session;
        boolean permitted = false;
        try {
            session.requireCapability(RemoteCapability.SHUTDOWN);
            permitted = true;
        } catch (final RemoteSecurityException e) {
            logger.warning("Remote shutdown request denied for principal: " + session.getPrincipal());
        }
        final boolean allowed = permitted;
        if (!shutdownAcknowledgements.tryAcquire()) {
            logger.warning("Remote shutdown request deferred because acknowledgement capacity is exhausted");
            return;
        }
        try {
            Thread.ofVirtual().name("jGnash MessageBus Shutdown").start(
                    () -> confirmShutdownAcknowledgement(state, allowed));
        } catch (final RuntimeException e) {
            shutdownAcknowledgements.release();
            logger.log(Level.WARNING, "Unable to schedule remote shutdown acknowledgement", e);
        }
    }

    private void confirmShutdownAcknowledgement(final SessionState state, final boolean permitted) {
        final RemoteSession session = state.session;
        final RemoteSession.FlowWriteResult result;
        try {
            result = session.sendFlowControlled(RemoteOpcodes.BUS_SHUTDOWN_ACK,
                    RemoteProtocol.payloadUtf8(permitted ? "OK" : "DENIED"),
                    limits.handshakeTimeoutMillis(),
                    () -> !session.isOpen() || isTerminated(state));
        } catch (final RemoteSecurityException e) {
            logger.log(Level.FINE, "Unable to send shutdown response", e);
            return;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.log(Level.FINE, "Interrupted sending shutdown response", e);
            return;
        } finally {
            shutdownAcknowledgements.release();
        }
        if (result != RemoteSession.FlowWriteResult.COMMITTED) {
            if (result == RemoteSession.FlowWriteResult.INDETERMINATE) {
                // The transport may still deliver the acknowledgement or may be closed; fence
                // the session without broadcasting shutdown side effects or shutting down.
                logger.warning("Remote shutdown acknowledgement outcome is indeterminate; "
                        + "fencing session without triggering shutdown");
                markTerminated(state);
                if (session.isOpen()) {
                    session.close();
                }
            } else if (permitted) {
                logger.warning("Remote shutdown aborted because acknowledgement write was not confirmed");
            }
            return;
        }
        if (!permitted) {
            return;
        }
        broadcast(RemoteOpcodes.BUS_SHUTTING_DOWN, new byte[0]);
        if (shutdownRequested.compareAndSet(false, true)) {
            // The acknowledgement write is already confirmed; this short delay only lets the
            // shutdown broadcast flush before the shutdown handler stops the server.
            try {
                Thread.sleep(100L);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            final Runnable handler = shutdownHandler;
            if (handler != null) {
                handler.run();
            }
        }
    }
}
