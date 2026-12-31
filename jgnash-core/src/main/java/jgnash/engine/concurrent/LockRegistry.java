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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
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
 * <p>Active lock names per session, total lock entries, live/pending owner tokens per session
 * and overall, and held/pending hold depth per owner are bounded. Ownership is indexed by
 * session and owner so disconnect cleanup only visits that session's bounded state, and empty
 * session state is reclaimed atomically.
 */
public final class LockRegistry {

    public enum Result {
        OK,
        TIMEOUT,
        ERROR,
        BUSY
    }

    private final ReentrantLock stateLock = new ReentrantLock();
    private final Map<String, ManagedLock> locks = new HashMap<>();
    private final Map<String, SessionState> sessions = new HashMap<>();
    private final int maxEntriesPerSession;
    private final int maxEntriesTotal;
    private final int maxOwnersPerSession;
    private final int maxOwnersTotal;
    private final int maxHoldsPerOwner;
    private int totalOwners;
    private int signalVisits;

    public LockRegistry() {
        this(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    public LockRegistry(final int maxEntriesPerSession, final int maxEntriesTotal) {
        this(maxEntriesPerSession, maxEntriesTotal, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    public LockRegistry(final int maxEntriesPerSession, final int maxEntriesTotal,
                        final int maxOwnersPerSession, final int maxOwnersTotal, final int maxHoldsPerOwner) {
        if (maxEntriesPerSession < 1 || maxEntriesTotal < 1 || maxOwnersPerSession < 1
                || maxOwnersTotal < 1 || maxHoldsPerOwner < 1) {
            throw new IllegalArgumentException("Lock registry bounds must be positive");
        }
        this.maxEntriesPerSession = maxEntriesPerSession;
        this.maxEntriesTotal = maxEntriesTotal;
        this.maxOwnersPerSession = maxOwnersPerSession;
        this.maxOwnersTotal = maxOwnersTotal;
        this.maxHoldsPerOwner = maxHoldsPerOwner;
    }

    public Result acquire(final String lockId, final String owner, final boolean write, final long timeoutMillis) {
        return acquire(lockId, owner, write, timeoutMillis, () -> false);
    }

    public Result acquire(final String lockId, final String owner, final boolean write, final long timeoutMillis,
                          final BooleanSupplier cancelled) {
        if (lockId == null || owner == null) {
            return Result.ERROR;
        }
        final String sessionId = sessionOf(owner);
        stateLock.lock();
        try {
            if (isCancelled(cancelled)) {
                return Result.ERROR;
            }
            final SessionState session = sessions.get(sessionId);
            if (session != null && session.closed) {
                return Result.ERROR;
            }
            final ManagedLock existing = locks.get(lockId);
            final SessionState targetSession;
            if (session == null) {
                targetSession = new SessionState();
                sessions.put(sessionId, targetSession);
            } else {
                targetSession = session;
            }
            final int nameCount = targetSession.nameRefs.getOrDefault(lockId, 0);
            if (nameCount == 0 && targetSession.nameRefs.size() >= maxEntriesPerSession) {
                // Roll back a newly-created session when the request is rejected.
                if (session == null) {
                    removeEmptySession(sessionId, targetSession);
                }
                return Result.BUSY;
            }
            if (existing == null && locks.size() >= maxEntriesTotal) {
                if (session == null) {
                    removeEmptySession(sessionId, targetSession);
                }
                return Result.BUSY;
            }
            OwnerRecord record = targetSession.owners.get(owner);
            final boolean newOwner = record == null;
            if (newOwner && targetSession.owners.size() >= maxOwnersPerSession) {
                if (session == null) {
                    removeEmptySession(sessionId, targetSession);
                }
                return Result.BUSY;
            }
            if (newOwner && totalOwners >= maxOwnersTotal) {
                if (session == null) {
                    removeEmptySession(sessionId, targetSession);
                }
                return Result.BUSY;
            }
            if (record == null) {
                record = new OwnerRecord();
                targetSession.owners.put(owner, record);
                totalOwners++;
            }
            if (record.heldHolds + record.pendingHolds >= maxHoldsPerOwner) {
                removeOwnerIfUnused(targetSession, owner, record);
                if (session == null) {
                    removeEmptySession(sessionId, targetSession);
                }
                return Result.BUSY;
            }
            final ManagedLock managedLock;
            if (existing == null) {
                managedLock = new ManagedLock();
                managedLock.changed = stateLock.newCondition();
                locks.put(lockId, managedLock);
            } else {
                managedLock = existing;
            }
            targetSession.nameRefs.merge(lockId, 1, Integer::sum);
            targetSession.pendingReservations++;
            record.pendingHolds++;
            managedLock.references++;

            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMillis));
            boolean granted = false;
            try {
                if (write) {
                    managedLock.waitingWriters++;
                }
                try {
                    while (true) {
                        if (targetSession.closed || isCancelled(cancelled)) {
                            cleanupFailedAcquisition(sessionId, targetSession, lockId, managedLock, owner, record);
                            return Result.ERROR;
                        }
                        final boolean canGrant = write ? canGrantWrite(managedLock, owner)
                                : canGrantRead(managedLock, owner);
                        if (canGrant) {
                            if (targetSession.closed || isCancelled(cancelled)) {
                                cleanupFailedAcquisition(sessionId, targetSession, lockId, managedLock, owner, record);
                                return Result.ERROR;
                            }
                            grant(managedLock, owner, record, lockId, write);
                            targetSession.pendingReservations--;
                            granted = true;
                            return Result.OK;
                        }
                        final long remaining = deadline - System.nanoTime();
                        if (remaining <= 0L) {
                            cleanupFailedAcquisition(sessionId, targetSession, lockId, managedLock, owner, record);
                            return Result.TIMEOUT;
                        }
                        try {
                            managedLock.changed.awaitNanos(remaining);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                            cleanupFailedAcquisition(sessionId, targetSession, lockId, managedLock, owner, record);
                            return Result.ERROR;
                        }
                    }
                } finally {
                    if (write) {
                        managedLock.waitingWriters = Math.max(0, managedLock.waitingWriters - 1);
                        if (!granted) {
                            signalLock(managedLock);
                        }
                    }
                }
            } finally {
                if (!granted) {
                    // cleanupFailedAcquisition already removed reservations and reclaimed empty state
                }
            }
        } finally {
            stateLock.unlock();
        }
    }

    private void grant(final ManagedLock managedLock, final String owner, final OwnerRecord record,
                       final String lockId, final boolean write) {
        record.pendingHolds--;
        final HoldCounts holds = record.holds.computeIfAbsent(lockId, k -> new HoldCounts());
        if (write) {
            if (managedLock.writer == null) {
                managedLock.writer = owner;
                managedLock.writes = 1;
            } else {
                managedLock.writes++;
            }
            holds.writes++;
        } else {
            managedLock.readers.merge(owner, 1, Integer::sum);
            holds.reads++;
        }
        record.heldHolds++;
    }

    private void cleanupFailedAcquisition(final String sessionId, final SessionState session, final String lockId,
                                          final ManagedLock managedLock, final String owner,
                                          final OwnerRecord record) {
        session.pendingReservations = Math.max(0, session.pendingReservations - 1);
        record.pendingHolds = Math.max(0, record.pendingHolds - 1);
        decrementNameRef(session, lockId);
        managedLock.references = Math.max(0, managedLock.references - 1);
        removeOwnerIfUnused(session, owner, record);
        if (managedLock.references == 0 && managedLock.writer == null && managedLock.readers.isEmpty()) {
            locks.remove(lockId, managedLock);
        }
        removeEmptySession(sessionId, session);
        signalLock(managedLock);
    }

    public boolean release(final String lockId, final String owner, final boolean write) {
        if (lockId == null || owner == null) {
            return false;
        }
        final String sessionId = sessionOf(owner);
        stateLock.lock();
        try {
            final ManagedLock managedLock = locks.get(lockId);
            final SessionState session = sessions.get(sessionId);
            if (managedLock == null || session == null) {
                return false;
            }
            final OwnerRecord record = session.owners.get(owner);
            if (record == null) {
                return false;
            }
            final HoldCounts holds = record.holds.get(lockId);
            if (holds == null) {
                return false;
            }
            boolean released = false;
            if (write) {
                if (holds.writes > 0 && owner.equals(managedLock.writer)) {
                    holds.writes--;
                    record.heldHolds--;
                    managedLock.writes--;
                    if (managedLock.writes <= 0) {
                        managedLock.writes = 0;
                        managedLock.writer = null;
                    }
                    released = true;
                }
            } else {
                if (holds.reads > 0) {
                    final Integer count = managedLock.readers.get(owner);
                    if (count != null) {
                        if (count <= 1) {
                            managedLock.readers.remove(owner);
                        } else {
                            managedLock.readers.put(owner, count - 1);
                        }
                    }
                    holds.reads--;
                    record.heldHolds--;
                    released = true;
                }
            }
            if (!released) {
                return false;
            }
            if (holds.reads == 0 && holds.writes == 0) {
                record.holds.remove(lockId);
            }
            decrementNameRef(session, lockId);
            managedLock.references = Math.max(0, managedLock.references - 1);
            removeOwnerIfUnused(session, owner, record);
            if (managedLock.references == 0 && managedLock.writer == null && managedLock.readers.isEmpty()) {
                locks.remove(lockId, managedLock);
            }
            removeEmptySession(sessionId, session);
            signalLock(managedLock);
            return true;
        } finally {
            stateLock.unlock();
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
        stateLock.lock();
        try {
            final SessionState session = sessions.get(sessionId);
            if (session == null) {
                return 0;
            }
            session.closed = true;
            int released = 0;
            final ArrayList<String> affectedLocks = new ArrayList<>(session.nameRefs.keySet());
            final ArrayList<ManagedLock> signalled = new ArrayList<>();
            for (final String lockId : affectedLocks) {
                final ManagedLock managedLock = locks.get(lockId);
                if (managedLock != null) {
                    signalled.add(managedLock);
                }
            }
            final Iterator<Map.Entry<String, OwnerRecord>> ownerIterator =
                    session.owners.entrySet().iterator();
            while (ownerIterator.hasNext()) {
                final Map.Entry<String, OwnerRecord> ownerEntry = ownerIterator.next();
                final String owner = ownerEntry.getKey();
                final OwnerRecord record = ownerEntry.getValue();
                final Iterator<Map.Entry<String, HoldCounts>> holdIterator =
                        record.holds.entrySet().iterator();
                while (holdIterator.hasNext()) {
                    final Map.Entry<String, HoldCounts> holdEntry = holdIterator.next();
                    final String lockId = holdEntry.getKey();
                    final HoldCounts holds = holdEntry.getValue();
                    final ManagedLock managedLock = locks.get(lockId);
                    if (managedLock != null) {
                        final int heldCount = holds.reads + holds.writes;
                        if (holds.reads > 0 && managedLock.readers.remove(owner) != null) {
                            released++;
                        }
                        if (holds.writes > 0 && owner.equals(managedLock.writer)) {
                            managedLock.writer = null;
                            managedLock.writes = 0;
                            released++;
                        }
                        if (heldCount > 0) {
                            managedLock.references = Math.max(0, managedLock.references - heldCount);
                            final Integer nameCount = session.nameRefs.get(lockId);
                            if (nameCount != null) {
                                final int remaining = nameCount - heldCount;
                                if (remaining <= 0) {
                                    session.nameRefs.remove(lockId);
                                } else {
                                    session.nameRefs.put(lockId, remaining);
                                }
                            }
                            if (managedLock.references == 0 && managedLock.writer == null
                                    && managedLock.readers.isEmpty()) {
                                locks.remove(lockId, managedLock);
                            }
                        }
                    }
                    holdIterator.remove();
                }
                record.heldHolds = 0;
                if (record.pendingHolds == 0) {
                    ownerIterator.remove();
                    totalOwners = Math.max(0, totalOwners - 1);
                }
            }
            for (final ManagedLock managedLock : signalled) {
                signalLock(managedLock);
            }
            if (session.pendingReservations == 0) {
                removeEmptySession(sessionId, session);
            }
            return released;
        } finally {
            stateLock.unlock();
        }
    }

    private void signalLock(final ManagedLock managedLock) {
        signalVisits++;
        managedLock.changed.signalAll();
    }

    /**
     * Wakes all lock waiters so cancelled requests can observe cancellation promptly. Used by
     * explicit cancellation only; session disconnect cleanup signals just the affected locks.
     */
    public void signalAll() {
        stateLock.lock();
        try {
            for (final ManagedLock managedLock : locks.values()) {
                signalLock(managedLock);
            }
        } finally {
            stateLock.unlock();
        }
    }

    int signalVisits() {
        stateLock.lock();
        try {
            return signalVisits;
        } finally {
            stateLock.unlock();
        }
    }

    int trackedLocks() {
        stateLock.lock();
        try {
            return locks.size();
        } finally {
            stateLock.unlock();
        }
    }

    int trackedSessions() {
        stateLock.lock();
        try {
            return sessions.size();
        } finally {
            stateLock.unlock();
        }
    }

    int trackedOwners() {
        stateLock.lock();
        try {
            return totalOwners;
        } finally {
            stateLock.unlock();
        }
    }

    private void decrementNameRef(final SessionState session, final String lockId) {
        final Integer count = session.nameRefs.get(lockId);
        if (count == null) {
            return;
        }
        if (count <= 1) {
            session.nameRefs.remove(lockId);
        } else {
            session.nameRefs.put(lockId, count - 1);
        }
    }

    private void removeOwnerIfUnused(final SessionState session, final String owner, final OwnerRecord record) {
        if (record.heldHolds == 0 && record.pendingHolds == 0) {
            if (session.owners.remove(owner, record)) {
                totalOwners = Math.max(0, totalOwners - 1);
            }
        }
    }

    private void removeEmptySession(final String sessionId, final SessionState session) {
        if (session.pendingReservations == 0 && session.owners.isEmpty() && session.nameRefs.isEmpty()) {
            sessions.remove(sessionId, session);
        }
    }

    private static boolean isCancelled(final BooleanSupplier cancelled) {
        return cancelled != null && cancelled.getAsBoolean();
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
        private Condition changed;
        private final Map<String, Integer> readers = new HashMap<>();
        private String writer;
        private int writes;
        private int waitingWriters;
        private int references;
    }

    private static final class SessionState {
        private final Map<String, Integer> nameRefs = new HashMap<>();
        private final Map<String, OwnerRecord> owners = new HashMap<>();
        private int pendingReservations;
        private boolean closed;
    }

    private static final class OwnerRecord {
        private final Map<String, HoldCounts> holds = new HashMap<>();
        private int heldHolds;
        private int pendingHolds;
    }

    private static final class HoldCounts {
        private int reads;
        private int writes;
    }
}
