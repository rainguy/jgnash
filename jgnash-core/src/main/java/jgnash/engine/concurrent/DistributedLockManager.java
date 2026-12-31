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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.logging.Level;
import java.util.logging.Logger;

import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteClientConnection;
import jgnash.engine.remote.RemoteClientDelegate;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteProtocol;
import jgnash.engine.remote.RemoteSecurityConfig;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.engine.remote.RemoteSession;
import jgnash.util.NotNull;

/**
 * Secure lock manager for distributed engine instances.
 *
 * <p>Requests are bound to the authenticated TLS session; lock ownership includes the
 * server-assigned session id and the client thread id. Each TCP/TLS connection is represented
 * as a distinct generation: pending requests, close notifications, invalidation, and the
 * engine invalidation fence are scoped to the exact generation that issued the request.
 *
 * @author Craig Cavanaugh
 */
public class DistributedLockManager implements LockManager {

    private static final Logger logger = Logger.getLogger(DistributedLockManager.class.getName());
    private static final int MAX_UNLOCK_BUSY_ATTEMPTS = 8;
    private static final long INITIAL_UNLOCK_RETRY_DELAY_MILLIS = 10L;
    private static final long MAX_UNLOCK_RETRY_DELAY_MILLIS = 250L;

    private final Map<String, DistributedReadWriteLock> lockMap = new ConcurrentHashMap<>();
    private final AtomicLong requestCounter = new AtomicLong();

    private final String host;
    private final int port;
    private final RemoteSecurityContext security;
    private final RemoteLimits limits;
    private final Object connectLock = new Object();
    private final Object connectMutex = new Object();
    private final Object holdLock = new Object();
    private final Map<String, Deque<ConnectionGeneration>> holdGenerations = new HashMap<>();
    private volatile ConnectionGeneration connection;
    private ConnectionGeneration pendingConnect;
    private long lifecycleEpoch;
    private volatile Runnable invalidationFence;

    public DistributedLockManager(final String host, final int port, final RemoteSecurityContext security) {
        this.host = Objects.requireNonNull(host, "host");
        this.port = port;
        this.security = Objects.requireNonNull(security, "security");
        this.limits = security.limits();
    }

    /**
     * Installs a callback that fences other database work (for example closing the loopback
     * JDBC tunnel) whenever the active lock session is invalidated or unexpectedly closed.
     */
    public void setInvalidationFence(final Runnable fence) {
        this.invalidationFence = fence;
    }

    private final class ConnectionGeneration {
        private final RemoteClientConnection connection;
        private final Map<String, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
        private final AtomicBoolean fenceTriggered = new AtomicBoolean(false);
        private final AtomicBoolean resourcesReaped = new AtomicBoolean(false);
        private volatile boolean retired;

        private ConnectionGeneration(final RemoteClientConnection connection) {
            this.connection = connection;
        }
    }

    private final class LockClientDelegate implements RemoteClientDelegate {
        private volatile ConnectionGeneration generation;

        @Override
        public void onConnected(final RemoteSession session) {
            // no-op
        }

        @Override
        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
            final ConnectionGeneration current = generation;
            try {
                if (RemoteOpcodes.isHeartbeat(frame.opcode())) {
                    return;
                }
                if (!RemoteOpcodes.LOCK_RESULT.equals(frame.opcode())) {
                    throw new RemoteSecurityException("Unsupported lock result opcode");
                }
                final String text = RemoteProtocol.decodeUtf8(frame.payload(), limits.maxMessageBytes());
                final String[] fields = RemoteProtocol.strictFields(text, 2);
                final String requestId = fields[0];
                RemoteProtocol.validateRequestId(requestId);
                final String status = fields[1];
                if (!switch (status) {
                    case "OK", "ERROR", "TIMEOUT", "BUSY" -> true;
                    default -> false;
                }) {
                    throw new RemoteSecurityException("Invalid remote lock status");
                }
                if (current == null) {
                    return;
                }
                final CompletableFuture<String> future = current.pending.remove(requestId);
                if (future != null) {
                    future.complete(status);
                } else {
                    logger.fine("Ignoring lock result for an unknown request id");
                }
            } catch (final RemoteSecurityException e) {
                session.failProtocol(e.getMessage());
            }
        }

        @Override
        public void onClosed(final RemoteSession session) {
            final ConnectionGeneration current = generation;
            if (current != null) {
                handleGenerationClosed(current);
            }
        }
    }

    private void handleGenerationClosed(final ConnectionGeneration generation) {
        final boolean wasCurrent;
        synchronized (connectLock) {
            wasCurrent = connection == generation;
            if (wasCurrent) {
                connection = null;
            }
            if (pendingConnect == generation) {
                pendingConnect = null;
            }
            generation.retired = true;
        }
        failPending(generation, new RemoteSecurityException("Remote lock connection closed"));
        if (wasCurrent) {
            triggerInvalidationFence(generation);
        }
        reapGeneration(generation, true);
    }

    /**
     * Starts the secure connection with the lock server. If an active connection already
     * exists the call is idempotent; an idle or replaced connection is fully retired and
     * closed before a new generation is installed.
     *
     * @return {@code true} if successful
     */
    public boolean connectToServer() {
        if (security.role() != RemoteSecurityConfig.Role.CLIENT) {
            logger.severe("Distributed lock manager requires a client security context");
            return false;
        }
        synchronized (connectMutex) {
            ConnectionGeneration stale = null;
            final long attemptEpoch;
            synchronized (connectLock) {
                final ConnectionGeneration current = connection;
                if (current != null && !current.retired && current.connection.isConnected()) {
                    return true;
                }
                if (current != null) {
                    connection = null;
                    stale = current;
                }
                attemptEpoch = lifecycleEpoch;
            }
            if (stale != null) {
                retireGeneration(stale, "Remote lock connection replaced");
            }

            final LockClientDelegate delegate = new LockClientDelegate();
            final RemoteClientConnection newConnection = new RemoteClientConnection(security, host, port,
                    RemoteChannel.LOCK, delegate);
            final ConnectionGeneration generation = new ConnectionGeneration(newConnection);
            delegate.generation = generation;
            final boolean registered;
            synchronized (connectLock) {
                registered = lifecycleEpoch == attemptEpoch;
                if (registered) {
                    pendingConnect = generation;
                }
            }
            if (!registered) {
                generation.retired = true;
                failPending(generation, new RemoteSecurityException("Remote lock connection closed during connect"));
                reapGeneration(generation, true);
                return false;
            }
            try {
                beforeConnectTransport(newConnection);
                if (!newConnection.connect()) {
                    newConnection.close();
                    synchronized (connectLock) {
                        if (pendingConnect == generation) {
                            pendingConnect = null;
                        }
                        generation.retired = true;
                    }
                    return false;
                }

                ConnectionGeneration previous = null;
                boolean keepNew = true;
                synchronized (connectLock) {
                    if (pendingConnect == generation) {
                        pendingConnect = null;
                    }
                    final ConnectionGeneration current = connection;
                    if (lifecycleEpoch != attemptEpoch) {
                        // disconnectFromServer() ran while the handshake was in progress.
                        keepNew = false;
                    } else if (current != null && !current.retired && current.connection.isConnected()) {
                        keepNew = false;
                    } else if (generation.retired || !generation.connection.isConnected()) {
                        // The new generation was retired or closed while the secure handshake was
                        // in progress (for example a concurrent close raced publication). Never
                        // install a dead generation.
                        keepNew = false;
                    } else {
                        previous = current;
                        connection = generation;
                    }
                }
                if (!keepNew) {
                    generation.retired = true;
                    failPending(generation, new RemoteSecurityException("Remote lock connection superseded"));
                    reapGeneration(generation, true);
                    synchronized (connectLock) {
                        final ConnectionGeneration current = connection;
                        if (lifecycleEpoch == attemptEpoch && current != null && !current.retired
                                && current.connection.isConnected()) {
                            return true;
                        }
                    }
                    return false;
                }
                if (previous != null) {
                    retireGeneration(previous, "Remote lock connection replaced");
                }
                logger.info("Secure connection made with Distributed Lock Server");
                return true;
            } finally {
                synchronized (connectLock) {
                    if (pendingConnect == generation) {
                        pendingConnect = null;
                    }
                }
            }
        }
    }

    /**
     * Test seam invoked after the pending generation is registered and before the secure
     * transport starts.
     */
    void beforeConnectTransport(final RemoteClientConnection connection) {
        // no-op in production
    }

    private void retireGeneration(final ConnectionGeneration generation, final String cause) {
        if (generation == null) {
            return;
        }
        generation.retired = true;
        failPending(generation, new RemoteSecurityException(cause));
        reapGeneration(generation, false);
    }

    private void reapGeneration(final ConnectionGeneration generation, final boolean async) {
        if (generation == null || !generation.resourcesReaped.compareAndSet(false, true)) {
            return;
        }
        if (async) {
            generation.connection.closeAsync();
        } else {
            generation.connection.close();
        }
    }

    /**
     * Disconnects from the lock server.
     */
    public void disconnectFromServer() {
        final ConnectionGeneration current;
        final ConnectionGeneration pending;
        synchronized (connectLock) {
            current = connection;
            connection = null;
            pending = pendingConnect;
            pendingConnect = null;
            lifecycleEpoch++;
        }
        if (current != null) {
            retireGeneration(current, "Remote lock connection closed");
        }
        if (pending != null) {
            retireGeneration(pending, "Remote lock connection closed during connect");
        }
        logger.info("Disconnected from the Distributed Lock Server");
    }

    @Override
    public synchronized ReentrantReadWriteLock getLock(final String lockId) {
        return lockMap.computeIfAbsent(lockId, DistributedReadWriteLock::new);
    }

    private void lock(final String lockId, final boolean write) {
        final LockReply reply = changeLockState(lockId, write, DistributedLockServer.LOCK, connection);
        if (!"OK".equals(reply.status())) {
            if (!reply.serverReply()) {
                // An interrupted, timed-out, or broken client-side wait leaves the server
                // acquisition indeterminate: it may still grant and hold the lock. Invalidate the
                // exact connection generation so the server cancels the pending acquisition and
                // releases any grant, and fence other DB work that may rely on those locks.
                invalidateLockSession(reply.generation());
                logger.log(Level.WARNING, "Remote lock acquisition outcome unknown for lock: {0} ({1}); "
                        + "session invalidated", new Object[]{lockId, reply.status()});
            } else {
                logger.log(Level.FINE, "Remote lock acquisition rejected for lock: {0} ({1})",
                        new Object[]{lockId, reply.status()});
            }
            throw new IllegalStateException("Unable to acquire remote lock for: " + lockId
                    + " (" + reply.status() + ')');
        }
        recordHoldGeneration(lockId, write, reply.generation());
    }

    private void unlock(final String lockId, final boolean write) {
        ConnectionGeneration pinned = popHoldGeneration(lockId, write);
        if (pinned == null) {
            pinned = connection;
        }
        final LockReply reply = releaseLockState(lockId, write, pinned);
        final String status = reply.status();
        if (!"OK".equals(status)) {
            invalidateLockSession(reply.generation());
            logger.log(Level.WARNING, "Remote unlock failed for lock: {0} ({1}); session invalidated",
                    new Object[]{lockId, status});
            throw new IllegalStateException("Unable to release remote lock for: " + lockId + " (" + status + ')');
        }
    }

    private LockReply releaseLockState(final String lockId, final boolean write,
                                       final ConnectionGeneration pinnedGeneration) {
        long delayMillis = INITIAL_UNLOCK_RETRY_DELAY_MILLIS;
        LockReply reply = new LockReply("ERROR", false, pinnedGeneration);
        for (int attempt = 1; attempt <= MAX_UNLOCK_BUSY_ATTEMPTS; attempt++) {
            reply = changeLockState(lockId, write, DistributedLockServer.UNLOCK, pinnedGeneration);
            if (!reply.serverReply() || !"BUSY".equals(reply.status())
                    || attempt == MAX_UNLOCK_BUSY_ATTEMPTS) {
                return reply;
            }
            try {
                Thread.sleep(delayMillis);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return new LockReply("INTERRUPTED", false, pinnedGeneration);
            }
            delayMillis = Math.min(MAX_UNLOCK_RETRY_DELAY_MILLIS, delayMillis * 2L);
        }
        return reply;
    }

    private static String holdKey(final String lockId, final boolean write) {
        return lockId + '\0' + (write ? "W" : "R") + '\0' + Thread.currentThread().getId();
    }

    private void recordHoldGeneration(final String lockId, final boolean write,
                                      final ConnectionGeneration generation) {
        if (generation == null) {
            return;
        }
        final String key = holdKey(lockId, write);
        synchronized (holdLock) {
            holdGenerations.computeIfAbsent(key, ignored -> new ArrayDeque<>()).addLast(generation);
        }
    }

    private ConnectionGeneration popHoldGeneration(final String lockId, final boolean write) {
        final String key = holdKey(lockId, write);
        synchronized (holdLock) {
            final Deque<ConnectionGeneration> generations = holdGenerations.get(key);
            if (generations == null || generations.isEmpty()) {
                return null;
            }
            final ConnectionGeneration generation = generations.removeLast();
            if (generations.isEmpty()) {
                holdGenerations.remove(key);
            }
            return generation;
        }
    }

    private void invalidateLockSession(final ConnectionGeneration generation) {
        if (generation == null) {
            return;
        }
        final boolean wasCurrent;
        synchronized (connectLock) {
            wasCurrent = connection == generation;
            if (wasCurrent) {
                connection = null;
            }
            generation.retired = true;
        }
        failPending(generation, new RemoteSecurityException("Remote lock session invalidated"));
        if (wasCurrent) {
            // Fence other backend work before closing the lock transport so no new lock owner can
            // observe stale in-flight backend operations from this session.
            triggerInvalidationFence(generation);
        }
        reapGeneration(generation, true);
    }

    private void triggerInvalidationFence(final ConnectionGeneration generation) {
        if (!generation.fenceTriggered.compareAndSet(false, true)) {
            return;
        }
        final Runnable fence = invalidationFence;
        if (fence != null) {
            try {
                fence.run();
            } catch (final RuntimeException e) {
                logger.log(Level.WARNING, "Remote lock invalidation fence failed", e);
            }
        }
    }

    private record LockReply(String status, boolean serverReply, ConnectionGeneration generation) {
    }

    private LockReply changeLockState(final String lockId, final boolean write, final String action,
                                      final ConnectionGeneration generation) {
        if (generation == null || generation.retired || !generation.connection.isConnected()) {
            return new LockReply("ERROR", false, generation);
        }
        final String requestId = "req-" + requestCounter.incrementAndGet();
        final CompletableFuture<String> response = new CompletableFuture<>();
        generation.pending.put(requestId, response);
        try {
            final String payload = requestId + ' ' + action + ' '
                    + RemoteProtocol.encodeBase64Url(lockId) + ' ' + Thread.currentThread().getId() + ' '
                    + (write ? DistributedLockServer.LOCK_TYPE_WRITE : DistributedLockServer.LOCK_TYPE_READ);
            generation.connection.send(RemoteOpcodes.LOCK, RemoteProtocol.payloadUtf8(payload));
            final long waitMillis = limits.maxLockWaitSeconds() * 1000L + 5000L;
            return new LockReply(response.get(waitMillis, TimeUnit.MILLISECONDS), true, generation);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return new LockReply("INTERRUPTED", false, generation);
        } catch (final TimeoutException e) {
            logger.log(Level.SEVERE, "Timed out waiting for remote lock response: {0}", lockId);
            return new LockReply("TIMEOUT", false, generation);
        } catch (final ExecutionException e) {
            return new LockReply("ERROR", false, generation);
        } catch (final RemoteSecurityException e) {
            logger.log(Level.WARNING, "Remote lock request failed: " + e.getMessage());
            return new LockReply("ERROR", false, generation);
        } finally {
            generation.pending.remove(requestId, response);
        }
    }

    private static void failPending(final ConnectionGeneration generation, final RemoteSecurityException cause) {
        for (final String key : generation.pending.keySet()) {
            final CompletableFuture<String> future = generation.pending.remove(key);
            if (future != null) {
                future.completeExceptionally(cause);
            }
        }
    }

    private final class DistributedReadWriteLock extends ReentrantReadWriteLock {

        private final String lockId;
        private final ReadLock readLock;
        private final WriteLock writeLock;

        DistributedReadWriteLock(final String lockId) {
            super();
            this.lockId = lockId;
            readLock = new ReadLock(this);
            writeLock = new WriteLock(this);
        }

        @Override
        @NotNull
        public ReentrantReadWriteLock.ReadLock readLock() {
            return readLock;
        }

        @Override
        @NotNull
        public ReentrantReadWriteLock.WriteLock writeLock() {
            return writeLock;
        }

        class ReadLock extends ReentrantReadWriteLock.ReadLock {

            ReadLock(final ReentrantReadWriteLock lock) {
                super(lock);
            }

            @Override
            public void lock() {
                DistributedLockManager.this.lock(lockId, false);
                super.lock();
            }

            @Override
            public void unlock() {
                try {
                    DistributedLockManager.this.unlock(lockId, false);
                } finally {
                    super.unlock();
                }
            }
        }

        class WriteLock extends ReentrantReadWriteLock.WriteLock {

            WriteLock(final ReentrantReadWriteLock lock) {
                super(lock);
            }

            @Override
            public void lock() {
                DistributedLockManager.this.lock(lockId, true);
                super.lock();
            }

            @Override
            public void unlock() {
                try {
                    DistributedLockManager.this.unlock(lockId, true);
                } finally {
                    super.unlock();
                }
            }
        }
    }
}
