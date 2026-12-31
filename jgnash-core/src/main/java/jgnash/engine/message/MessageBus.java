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
package jgnash.engine.message;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import jgnash.engine.DataStoreType;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.util.DefaultDaemonThreadFactory;

/**
 * Thread safe Message Bus.
 *
 * Listeners are stored in a CopyOnWriteArraySet to prevent duplicate listeners
 * and to ease the burden of synchronizing against multiple threads.  The iterator
 * must be used for access, but removal of weak references must be done through the
 * set, not the iterator.
 *
 * @author Craig Cavanaugh
 */
public class MessageBus {

    /**
     * Maximum wait to get a valid response from the remote message bus before giving up.
     */
    private static final long MAX_LATENCY = 5L * 1000L;

    private static final Logger logger = Logger.getLogger(MessageBus.class.getName());

    private final ConcurrentMap<MessageChannel, Set<WeakReference<MessageListener>>> map = new ConcurrentHashMap<>();

    private static final int MAX_PENDING_EVENTS = 256;
    // A single FIFO dispatcher preserves listener order across local and network events. Local
    // events are always admitted asynchronously; network-origin admission is explicitly bounded.
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(),
            new DefaultDaemonThreadFactory("Message Bus Executor"));
    private final AtomicInteger pendingRemoteEvents = new AtomicInteger();

    private volatile MessageBusClient messageBusClient = null;

    private static final Map<String, MessageBus> busMap = new HashMap<>();

    private static final String DEFAULT = "default";

    /** Name given to this message bus instance. */
    private final String busName;

    private MessageBus(final String busName) {
        this.busName = busName;
    }

    /**
     * Set message bus to post remote messages using a secure TLS 1.3 client identity.
     *
     * @param host message server name or IP address
     * @param port message server port
     * @param security configured client security context
     * @return {@code true} if connection to the remote server was successful
     */
    public synchronized boolean setRemote(final String host, final int port, final RemoteSecurityContext security) {
        if (security == null || security.role() != jgnash.engine.remote.RemoteSecurityConfig.Role.CLIENT) {
            logger.severe("A configured client remote security context is required for remote connections");
            return false;
        }
        disconnectFromServer();
        return connectToServer(host, port, security);
    }

    /**
     * Set message bus for local operation.
     */
    public synchronized void setLocal() {
        disconnectFromServer();
    }

    /**
     * Returns the message bus instance intended for UI use only.
     *
     * @return an instance of a MessageBus
     */
    public static synchronized MessageBus getInstance() {
        return getInstance(DEFAULT);
    }

    public static synchronized MessageBus getInstance(final String name) {
        return busMap.computeIfAbsent(name, k -> new MessageBus(name));
    }

    public String getRemoteDataBasePath() {
        final MessageBusClient client = messageBusClient;
        if (client != null) {
            return client.getDataBasePath();
        }
        return null;
    }

    public DataStoreType getRemoteDataStoreType() {
        final MessageBusClient client = messageBusClient;
        if (client != null) {
            return client.getDataStoreType();
        }
        return null;
    }

    private void disconnectFromServer() {
        final MessageBusClient client = messageBusClient;
        if (client != null) {
            messageBusClient = null;
            client.disconnectFromServer();
        }
    }

    /**
     * Issues an authenticated shutdown request to a remote server.
     *
     * @param remoteHost message server name or IP address
     * @param remotePort message server port
     * @param security configured client security context with an identity authorized for SHUTDOWN
     * @return {@code true} if the server accepted and acknowledged the shutdown request
     */
    public boolean shutDownRemoteServer(final String remoteHost, final int remotePort,
                                        final RemoteSecurityContext security) {
        if (remoteHost == null || remotePort <= 0) {
            throw new IllegalArgumentException();
        }
        if (security == null || security.role() != jgnash.engine.remote.RemoteSecurityConfig.Role.CLIENT) {
            logger.severe("A configured client remote security context is required to shut down a remote server");
            return false;
        }

        final MessageBusClient client = new MessageBusClient(remoteHost, remotePort, busName, security);

        try {
            if (client.connectToServer()) {
                final boolean result = client.requestShutdown(MAX_LATENCY);
                if (!result) {
                    logger.warning("Remote shutdown request was not accepted by the server");
                }
                return result;
            }
            return false;
        } finally {
            client.disconnectFromServer();
        }
    }

    private boolean connectToServer(final String remoteHost, final int remotePort,
                                   final RemoteSecurityContext security) {
        if (remoteHost == null || remotePort <= 0) {
            throw new IllegalArgumentException();
        }

        final MessageBusClient client = new MessageBusClient(remoteHost, remotePort, busName, security);

        if (client.connectToServer()) {
            final boolean metadata = client.awaitMetadata(MAX_LATENCY);
            if (metadata) {
                messageBusClient = client;
                return true;
            }
            client.disconnectFromServer();
            logger.warning("Did not receive a valid response from the server");
            return false;
        }
        client.disconnectFromServer();
        return false;
    }

    public void registerListener(final MessageListener listener, final MessageChannel... channels) {
        for (final MessageChannel channel : channels) {
            final Set<WeakReference<MessageListener>> set
                    = map.computeIfAbsent(channel, k -> new CopyOnWriteArraySet<>());

            if (containsListener(listener, channel)) {
                logger.severe("An attempt was made to install a duplicate listener");
                logStackTrace();
            } else {
                set.add(new WeakReference<>(listener));
            }
        }
    }

    private static void logStackTrace() {
        final StringBuilder trace = new StringBuilder("Stack Trace" + System.lineSeparator());

        for (final StackTraceElement element : Thread.currentThread().getStackTrace()) {
            trace.append("\tat ").append(element).append(System.lineSeparator());
        }

        logger.log(Level.SEVERE, trace.toString());
    }

    public void unregisterListener(final MessageListener listener, final MessageChannel... channels) {
        for (MessageChannel channel : channels) {
            Set<WeakReference<MessageListener>> set = map.get(channel);

            if (set != null) {
                for (WeakReference<MessageListener> ref : set) {
                    MessageListener l = ref.get();
                    if (l == null || l == listener) {
                        set.remove(ref);
                    }
                }
            }
        }
    }

    private boolean containsListener(final MessageListener listener, final MessageChannel channel) {
        Set<WeakReference<MessageListener>> set = map.get(channel);

        if (set != null) {
            for (WeakReference<MessageListener> ref : set) {
                MessageListener l = ref.get();
                if (l == listener) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Fires an event and blocks until all listeners have processed it.
     *
     * @param message {@code Message} to send
     */
    public void fireBlockingEvent(final Message message) {
        final Future<Void> future = fireEvent(message);

        // spin until everyone has consumed the event
        while(!future.isDone()) {
            Thread.onSpinWait();
        }
    }

    /**
     * Fires and event to all listeners and return immediately with a {@code Future}
     * @param message {@code Message} to send
     *
     * @return {@code Future} indicating when all listeners have processed the event
     */
    public Future<Void> fireEvent(final Message message) {
        final Runnable dispatch = createDispatchTask(message);
        return pool.submit(Executors.callable(dispatch, null));
    }

    /**
     * Submits a network-origin event to the bounded listener handoff queue without blocking.
     * The event is dispatched asynchronously on the same single FIFO dispatcher as local events.
     *
     * @param message remote message to dispatch
     * @return {@code true} when queued; {@code false} when the bounded handoff queue is saturated
     */
    boolean fireRemoteEvent(final Message message) {
        if (pendingRemoteEvents.incrementAndGet() > MAX_PENDING_EVENTS) {
            pendingRemoteEvents.decrementAndGet();
            return false;
        }
        final Runnable dispatch = createDispatchTask(message);
        try {
            pool.execute(() -> {
                pendingRemoteEvents.decrementAndGet();
                dispatch.run();
            });
            return true;
        } catch (final RejectedExecutionException e) {
            pendingRemoteEvents.decrementAndGet();
            return false;
        }
    }

    private Runnable createDispatchTask(final Message message) {
        return () -> {
            final Set<WeakReference<MessageListener>> staleListener = new HashSet<>();

            // Look for and post to local listeners
            final Set<WeakReference<MessageListener>> set = map.get(message.getChannel());

            if (set != null) {
                for (final WeakReference<MessageListener> ref : set) {
                    MessageListener l = ref.get();
                    if (l != null) {
                        l.messagePosted(message);
                    } else {
                        staleListener.add(ref);
                    }
                }
            }

            // purge stale references to prevent a slowdown and wasted memory during a long application session
            for (final WeakReference<MessageListener> staleReference : staleListener) {
                set.remove(staleReference);
            }

            /* Post a remote message if configured to do so and filter system events.
             *
             * Do not re-post a remote message otherwise it will just loop through the
             * remote message system
             * */
            final MessageBusClient client = messageBusClient;
            if (!message.isRemote() && client != null && message.getChannel() != MessageChannel.SYSTEM) {
                client.sendRemoteMessage(message);
            }
        };
    }

}
