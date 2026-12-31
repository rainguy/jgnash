/*
 * jGnash, a personal finance application
 * Copyright (C) 2001-2020 Craig Cavanaugh
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package jgnash.engine.concurrent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 *
 * <p>The number of active lock names per session and the total number of active lock entries
 * are bounded; entries with no held owners and no in-flight acquisitions are reclaimed safely.
 */
public final class LockRegistry {

    public enum Result {
        OK,
        TIMEOUT,
        ERROR,
        BUSY
    }

    private final Object entryLock = new Object();
    private final Map<String, ManagedLock> locks = new HashMap<>();
    private final Map<String, Map<String, Integer>> sessionLockNames = new HashMap<>();
    private final int maxEntriesPerSession;
    private final int maxEntriesTotal;

    public LockRegistry() {
        this(Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    public LockRegistry(final int maxEntriesPerSession, final int maxEntriesTotal) {
        if (maxEntriesPerSession < 1 || maxEntriesTotal < 1) {
            throw new IllegalArgumentException("Lock entry bounds must be positive");
        }
        this.maxEntriesPerSession = maxEntriesPerSession;
        this.maxEntriesTotal = maxEntriesTotal;
    }

    public Result acquire(final String lockId, final String owner, final boolean write, final long timeoutMillis) {
        return acquire(lockId, owner, write, timeoutMillis, () -> false);
    }

    public Result acquire(final String lockId, final String owner, final boolean write, final long timeoutMillis,
                          final BooleanSupplier cancelled) {
        if (lockId == null || owner == null) {
            return Result.ERROR;
        }
        final String session = sessionOf(owner);
        final ManagedLock managedLock;
        synchronized (entryLock) {
            Map<String, Integer> names = sessionLockNames.get(session);
            final boolean ownsName = names != null && names.containsKey(lockId);
            if (!ownsName && names != null && names.size() >= maxEntriesPerSession) {
                return Result.BUSY;
            }
            ManagedLock existing = locks.get(lockId);
            if (existing == null && locks.size() >= maxEntriesTotal) {
                return Result.BUSY;
            }
            if (names == null) {
                names = new HashMap<>();
                sessionLockNames.put(session, names);
            }
            if (existing == null) {
                existing = new ManagedLock();
                locks.put(lockId, existing);
            }
            names.merge(lockId, 1, Integer::sum);
            existing.references++;
            managedLock = existing;
        }

        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
        Result result = Result.ERROR;
        try {
            managedLock.mutex.lock();
            try {
                boolean granted = false;
                if (write) {
                    managedLock.waitingWriters++;
                }
                try {
                    while (true) {
                        if (cancelled != null && cancelled.getAsBoolean()) {
                            result = Result.ERROR;
                            return result;
                        }
                        final boolean canGrant = write ? canGrantWrite(managedLock, owner)
                                : canGrantRead(managedLock, owner);
                        if (canGrant) {
                            if (cancelled != null && cancelled.getAsBoolean()) {
                                result = Result.ERROR;
                                return result;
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
                                result = Result.ERROR;
                                return result;
                            }
                            granted = true;
                            result = Result.OK;
                            return result;
                        }
                        final long remaining = deadline - System.nanoTime();
                        if (remaining <= 0L) {
                            result = Result.TIMEOUT;
                            return result;
                        }
                        try {
                            managedLock.changed.awaitNanos(remaining);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                            result = Result.ERROR;
                            return result;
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
        } finally {
            if (result != Result.OK) {
                decrementSessionName(session, lockId);
            }
            releaseReference(lockId, managedLock);
        }
    }

    public boolean release(final String lockId, final String owner, final boolean write) {
        if (lockId == null || owner == null) {
            return false;
        }
        final ManagedLock managedLock;
        synchronized (entryLock) {
            managedLock = locks.get(lockId);
        }
        if (managedLock == null) {
            return false;
        }
        boolean released = false;
        managedLock.mutex.lock();
        try {
            if (write) {
                if (owner.equals(managedLock.writer)) {
                    managedLock.writes--;
                    if (managedLock.writes <= 0) {
                        managedLock.writes = 0;
                        managedLock.writer = null;
                    }
                    released = true;
                }
            } else {
                final Integer count = managedLock.readers.get(owner);
                if (count != null) {
                    if (count <= 1) {
                        managedLock.readers.remove(owner);
                    } else {
                        managedLock.readers.put(owner, count - 1);
                    }
                    released = true;
                }
            }
            if (released) {
                managedLock.changed.signalAll();
            }
        } finally {
            managedLock.mutex.unlock();
        }
        if (released) {
            decrementSessionName(sessionOf(owner), lockId);
            removeIfIdle(lockId, managedLock);
        }
        return released;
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
        final List<String> lockIds;
        synchronized (entryLock) {
            final Map<String, Integer> names = sessionLockNames.remove(sessionId);
            if (names == null || names.isEmpty()) {
                return 0;
            }
            lockIds = new ArrayList<>(names.keySet());
        }
        final String prefix = sessionId + ':';
        int released = 0;
        for (final String lockId : lockIds) {
            final ManagedLock managedLock;
            synchronized (entryLock) {
                managedLock = locks.get(lockId);
            }
            if (managedLock == null) {
                continue;
            }
            boolean changed = false;
            managedLock.mutex.lock();
            try {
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
            if (changed) {
                removeIfIdle(lockId, managedLock);
            }
        }
        return released;
    }

    /**
     * Wakes all lock waiters so cancelled requests can observe cancellation promptly.
     */
    public void signalAll() {
        final List<ManagedLock> snapshot;
        synchronized (entryLock) {
            snapshot = new ArrayList<>(locks.values());
        }
        for (final ManagedLock managedLock : snapshot) {
            managedLock.mutex.lock();
            try {
                managedLock.changed.signalAll();
            } finally {
                managedLock.mutex.unlock();
            }
        }
    }

    int trackedLocks() {
        synchronized (entryLock) {
            return locks.size();
        }
    }

    private void decrementSessionName(final String session, final String lockId) {
        synchronized (entryLock) {
            final Map<String, Integer> names = sessionLockNames.get(session);
            if (names == null) {
                return;
            }
            final Integer count = names.get(lockId);
            if (count == null) {
                return;
            }
            if (count <= 1) {
                names.remove(lockId);
            } else {
                names.put(lockId, count - 1);
            }
        }
    }

    private void releaseReference(final String lockId, final ManagedLock managedLock) {
        synchronized (entryLock) {
            managedLock.references--;
            if (managedLock.references <= 0) {
                managedLock.references = 0;
                removeIfIdleLocked(lockId, managedLock);
            }
        }
    }

    private void removeIfIdle(final String lockId, final ManagedLock managedLock) {
        synchronized (entryLock) {
            removeIfIdleLocked(lockId, managedLock);
        }
    }

    private void removeIfIdleLocked(final String lockId, final ManagedLock managedLock) {
        if (managedLock.references != 0) {
            return;
        }
        managedLock.mutex.lock();
        try {
            if (managedLock.references == 0 && managedLock.writer == null && managedLock.readers.isEmpty()) {
                locks.remove(lockId, managedLock);
            }
        } finally {
            managedLock.mutex.unlock();
        }
    }

    private static String sessionOf(final String owner) {
        final int separator = owner.indexOf(':');
        return separator > 0 ? owner.substring(0, separator) : owner;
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
        private int references;
    }
}
