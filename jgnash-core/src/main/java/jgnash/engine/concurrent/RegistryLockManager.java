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

import java.util.concurrent.locks.ReentrantReadWriteLock;

import jgnash.util.NotNull;

/**
 * In-process {@link LockManager} backed by a shared {@link LockRegistry}, so a server-side
 * engine and authenticated remote sessions coordinate on the same lock state.
 */
public final class RegistryLockManager implements LockManager {

    private final LockRegistry registry;
    private final String ownerPrefix;
    private final long timeoutMillis;

    public RegistryLockManager(final LockRegistry registry, final String ownerPrefix, final long timeoutMillis) {
        this.registry = registry;
        this.ownerPrefix = ownerPrefix;
        this.timeoutMillis = timeoutMillis;
    }

    @Override
    public ReentrantReadWriteLock getLock(final String lockId) {
        return new RegistryReadWriteLock(lockId);
    }

    private String currentOwner() {
        return ownerPrefix + ':' + Thread.currentThread().getId();
    }

    private final class RegistryReadWriteLock extends ReentrantReadWriteLock {

        private final String lockId;
        private final ReadLock readLock;
        private final WriteLock writeLock;

        private RegistryReadWriteLock(final String lockId) {
            this.lockId = lockId;
            this.readLock = new ReadLock(this);
            this.writeLock = new WriteLock(this);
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
                final LockRegistry.Result result = registry.acquire(lockId, currentOwner(), false, timeoutMillis);
                if (result != LockRegistry.Result.OK) {
                    throw new IllegalStateException("Unable to acquire read lock for: " + lockId + " (" + result + ')');
                }
                super.lock();
            }

            @Override
            public void unlock() {
                try {
                    super.unlock();
                } finally {
                    registry.release(lockId, currentOwner(), false);
                }
            }
        }

        class WriteLock extends ReentrantReadWriteLock.WriteLock {

            WriteLock(final ReentrantReadWriteLock lock) {
                super(lock);
            }

            @Override
            public void lock() {
                final LockRegistry.Result result = registry.acquire(lockId, currentOwner(), true, timeoutMillis);
                if (result != LockRegistry.Result.OK) {
                    throw new IllegalStateException("Unable to acquire write lock for: " + lockId + " (" + result + ')');
                }
                super.lock();
            }

            @Override
            public void unlock() {
                try {
                    super.unlock();
                } finally {
                    registry.release(lockId, currentOwner(), true);
                }
            }
        }
    }
}
