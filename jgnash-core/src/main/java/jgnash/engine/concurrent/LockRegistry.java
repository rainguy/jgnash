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

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Shared read/write lock state keyed by lock id and owner token.
 *
 * <p>Owner tokens for remote sessions are {@code sessionId:threadId}; owner tokens for
 * in-process engine operations are {@code local:threadId}. Lock ownership is bound to the
 * authenticated session, so one session can never release another session's locks.
 */
public final class LockRegistry {

    public enum Result {
        OK,
        TIMEOUT,
        ERROR
    }

    private final Map<String, ManagedLock> locks = new ConcurrentHashMap<>();

    public Result acquire(final String lockId, final String owner, final boolean write, final long timeoutMillis) {
        return acquire(lockId, owner, write, timeoutMillis, () -> false);
    }

    public Result acquire(final String lockId, final String owner, final boolean write, final long timeoutMillis,
                          final BooleanSupplier cancelled) {
        if (lockId == null || owner == null) {
            return Result.ERROR;
        }
        final ManagedLock managedLock = locks.computeIfAbsent(lockId, k -> new ManagedLock());
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));

        managedLock.mutex.lock();
        try {
            boolean granted = false;
            if (write) {
                managedLock.waitingWriters++;
            }
            try {
                while (true) {
                    if (cancelled != null && cancelled.getAsBoolean()) {
                        return Result.ERROR;
                    }
                    final boolean canGrant = write ? canGrantWrite(managedLock, owner)
                            : canGrantRead(managedLock, owner);
                    if (canGrant) {
                        if (cancelled != null && cancelled.getAsBoolean()) {
                            return Result.ERROR;
                        }
                        if (write) {
                            if (managedLock.writer == null) {
                                managedLock.writer = owner;
                                managedLock.writes = 1;
                            } else {
                                managedLock.writes++;
                            }
                        } else {
                            managedLock.readers.merge(owner, 1, Integer::sum);
                        }
                        if (cancelled != null && cancelled.getAsBoolean()) {
                            if (write) {
                                managedLock.writes--;
                                if (managedLock.writes <= 0) {
                                    managedLock.writes = 0;
                                    managedLock.writer = null;
                                }
                            } else {
                                final Integer count = managedLock.readers.get(owner);
                                if (count != null && count <= 1) {
                                    managedLock.readers.remove(owner);
                                } else if (count != null) {
                                    managedLock.readers.put(owner, count - 1);
                                }
                            }
                            managedLock.changed.signalAll();
                            return Result.ERROR;
                        }
                        granted = true;
                        return Result.OK;
                    }
                    final long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L) {
                        return Result.TIMEOUT;
                    }
                    try {
                        managedLock.changed.awaitNanos(remaining);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return Result.ERROR;
                    }
                }
            } finally {
                if (write) {
                    managedLock.waitingWriters = Math.max(0, managedLock.waitingWriters - 1);
                    if (!granted) {
                        managedLock.changed.signalAll();
                    }
                }
            }
        } finally {
            managedLock.mutex.unlock();
        }
    }

    public boolean release(final String lockId, final String owner, final boolean write) {
        if (lockId == null || owner == null) {
            return false;
        }
        final ManagedLock managedLock = locks.get(lockId);
        if (managedLock == null) {
            return false;
        }
        managedLock.mutex.lock();
        try {
            if (write) {
                if (!owner.equals(managedLock.writer)) {
                    return false;
                }
                managedLock.writes--;
                if (managedLock.writes <= 0) {
                    managedLock.writes = 0;
                    managedLock.writer = null;
                }
            } else {
                final Integer count = managedLock.readers.get(owner);
                if (count == null) {
                    return false;
                }
                if (count <= 1) {
                    managedLock.readers.remove(owner);
                } else {
                    managedLock.readers.put(owner, count - 1);
                }
            }
            managedLock.changed.signalAll();
            return true;
        } finally {
            managedLock.mutex.unlock();
        }
    }

    /**
     * Releases every lock held by a closed session.
     *
     * @param sessionId server-assigned session identifier
     * @return number of lock owners released
     */
    public int releaseSession(final String sessionId) {
        if (sessionId == null) {
            return 0;
        }
        final String prefix = sessionId + ':';
        int released = 0;
        for (final ManagedLock managedLock : locks.values()) {
            managedLock.mutex.lock();
            try {
                boolean changed = false;
                final Set<String> readerKeys = new HashSet<>(managedLock.readers.keySet());
                for (final String key : readerKeys) {
                    if (key.startsWith(prefix)) {
                        managedLock.readers.remove(key);
                        released++;
                        changed = true;
                    }
                }
                if (managedLock.writer != null && managedLock.writer.startsWith(prefix)) {
                    managedLock.writer = null;
                    managedLock.writes = 0;
                    released++;
                    changed = true;
                }
                if (changed) {
                    managedLock.changed.signalAll();
                }
            } finally {
                managedLock.mutex.unlock();
            }
        }
        return released;
    }

    /**
     * Wakes all lock waiters so cancelled requests can observe cancellation promptly.
     */
    public void signalAll() {
        for (final ManagedLock managedLock : locks.values()) {
            managedLock.mutex.lock();
            try {
                managedLock.changed.signalAll();
            } finally {
                managedLock.mutex.unlock();
            }
        }
    }

    private static boolean canGrantRead(final ManagedLock managedLock, final String owner) {
        if (managedLock.writer != null) {
            return managedLock.writer.equals(owner);
        }
        if (managedLock.readers.containsKey(owner)) {
            return true;
        }
        return managedLock.waitingWriters == 0;
    }

    private static boolean canGrantWrite(final ManagedLock managedLock, final String owner) {
        if (!managedLock.readers.isEmpty()) {
            return false;
        }
        return managedLock.writer == null || managedLock.writer.equals(owner);
    }

    private static final class ManagedLock {
        private final ReentrantLock mutex = new ReentrantLock();
        private final Condition changed = mutex.newCondition();
        private final Map<String, Integer> readers = new HashMap<>();
        private String writer;
        private int writes;
        private int waitingWriters;
    }
}
