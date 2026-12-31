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

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LockRegistryTest {

    @Test
    void readersShareAndWriterExcludesReaders() {
        final LockRegistry registry = new LockRegistry();

        assertEquals(LockRegistry.Result.OK, registry.acquire("lock", "a:1", false, 1000L));
        assertEquals(LockRegistry.Result.OK, registry.acquire("lock", "b:1", false, 1000L));
        assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("lock", "c:1", true, 100L));
        assertTrue(registry.release("lock", "a:1", false));

        assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("lock", "c:1", true, 100L));
        assertTrue(registry.release("lock", "b:1", false));
        assertEquals(LockRegistry.Result.OK, registry.acquire("lock", "c:1", true, 1000L));

        assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("lock", "d:1", false, 100L));
        assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("lock", "d:1", true, 100L));
        assertTrue(registry.release("lock", "c:1", true));

        assertEquals(LockRegistry.Result.OK, registry.acquire("lock", "d:1", false, 1000L));
        assertTrue(registry.release("lock", "d:1", false));
        assertFalse(registry.release("lock", "d:1", false));
    }

    @Test
    void reentrantReadAndWriteCountsAreTracked() {
        final LockRegistry registry = new LockRegistry();

        assertEquals(LockRegistry.Result.OK, registry.acquire("lock", "a:1", true, 1000L));
        assertEquals(LockRegistry.Result.OK, registry.acquire("lock", "a:1", true, 1000L));
        assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("lock", "b:1", true, 100L));

        assertTrue(registry.release("lock", "a:1", true));
        assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("lock", "b:1", false, 100L));
        assertFalse(registry.release("lock", "b:1", true));

        assertTrue(registry.release("lock", "a:1", true));
        assertEquals(LockRegistry.Result.OK, registry.acquire("lock", "b:1", true, 1000L));
        assertTrue(registry.release("lock", "b:1", true));
    }

    @Test
    void releaseSessionReleasesOnlyMatchingSessionLocks() {
        final LockRegistry registry = new LockRegistry();

        assertEquals(LockRegistry.Result.OK, registry.acquire("l1", "sessA:1", true, 1000L));
        assertEquals(LockRegistry.Result.OK, registry.acquire("l2", "sessB:1", true, 1000L));
        assertEquals(LockRegistry.Result.OK, registry.acquire("l3", "sessA:2", false, 1000L));
        assertEquals(LockRegistry.Result.OK, registry.acquire("l4", "sessAB:1", true, 1000L));

        assertEquals(2, registry.releaseSession("sessA"));
        assertEquals(0, registry.releaseSession("sessA"));

        assertEquals(LockRegistry.Result.OK, registry.acquire("l1", "x:1", true, 100L));
        assertTrue(registry.release("l1", "x:1", true));
        assertEquals(LockRegistry.Result.OK, registry.acquire("l3", "x:1", false, 100L));
        assertTrue(registry.release("l3", "x:1", false));

        assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("l2", "x:1", true, 100L));
        assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("l4", "x:1", true, 100L));
        assertFalse(registry.release("l3", "sessA:2", false));

        assertTrue(registry.release("l2", "sessB:1", true));
        assertTrue(registry.release("l4", "sessAB:1", true));
    }

    @Test
    void waitingWritersBlockNewReadersForFairness() throws Exception {
        final LockRegistry registry = new LockRegistry();
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            assertEquals(LockRegistry.Result.OK, registry.acquire("lock", "reader:1", false, 1000L));
            final Future<LockRegistry.Result> writer =
                    executor.submit(() -> registry.acquire("lock", "writer:1", true, 2000L));
            Thread.sleep(250L);

            assertEquals(LockRegistry.Result.TIMEOUT, registry.acquire("lock", "reader:2", false, 100L));

            assertTrue(registry.release("lock", "reader:1", false));
            assertEquals(LockRegistry.Result.OK, writer.get(3, TimeUnit.SECONDS));
            assertTrue(registry.release("lock", "writer:1", true));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void invalidArgumentsReturnErrorOrFalse() {
        final LockRegistry registry = new LockRegistry();
        assertEquals(LockRegistry.Result.ERROR, registry.acquire(null, "a:1", true, 10L));
        assertEquals(LockRegistry.Result.ERROR, registry.acquire("lock", null, true, 10L));
        assertFalse(registry.release(null, "a:1", true));
        assertFalse(registry.release("lock", null, true));
        assertFalse(registry.release("missing", "a:1", true));
    }

    @Test
    void activeLockNamesAreBoundedAndIdleEntriesAreReclaimed() {
        final LockRegistry registry = new LockRegistry(1, 2);

        assertEquals(LockRegistry.Result.OK, registry.acquire("l1", "sessA:1", true, 1000L));
        assertEquals(LockRegistry.Result.BUSY, registry.acquire("l2", "sessA:2", false, 100L),
                "a session must not hold an unbounded number of active lock names");
        assertEquals(LockRegistry.Result.OK, registry.acquire("l2", "sessB:1", true, 1000L));
        assertEquals(LockRegistry.Result.BUSY, registry.acquire("l3", "sessC:1", true, 100L),
                "total active lock entries must be bounded");
        assertEquals(2, registry.trackedLocks());

        assertTrue(registry.release("l1", "sessA:1", true));
        assertEquals(1, registry.trackedLocks(), "released idle lock entries must be reclaimed");
        assertEquals(LockRegistry.Result.OK, registry.acquire("l3", "sessC:1", true, 1000L));
        assertEquals(2, registry.trackedLocks());

        assertEquals(1, registry.releaseSession("sessB"));
        assertEquals(1, registry.trackedLocks());
        assertEquals(1, registry.releaseSession("sessC"));
        assertEquals(0, registry.trackedLocks());
    }

    @Test
    void pendingAcquisitionNamesCountUntilTheRequestSettles() throws Exception {
        final LockRegistry registry = new LockRegistry(1, 1);
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            assertEquals(LockRegistry.Result.OK, registry.acquire("held", "holder:1", true, 1000L));
            final Future<LockRegistry.Result> waiter =
                    executor.submit(() -> registry.acquire("held", "sessA:1", true, 5000L));
            Thread.sleep(150L);
            assertEquals(LockRegistry.Result.BUSY, registry.acquire("third", "sessB:1", true, 100L),
                    "a pending acquisition's lock entry still counts against the total bound");
            assertTrue(registry.release("held", "holder:1", true));
            assertEquals(LockRegistry.Result.OK, waiter.get(3, TimeUnit.SECONDS));
            assertTrue(registry.release("held", "sessA:1", true));
            assertEquals(0, registry.trackedLocks());
        } finally {
            executor.shutdownNow();
        }
    }
}
