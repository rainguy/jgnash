/*
 * jGnash, a personal finance application
 * Copyright (C) 2001-2026 Craig Cavanaugh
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
package jgnash.engine.xstream;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jgnash.engine.Transaction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XStreamTransactionDAODurabilityTest {

    @TempDir
    Path tempDir;

    @Test
    void ordinaryCommitWriterWaitsForCheckedPublicationAndRollback() throws Exception {
        final PausingTransaction transaction = new PausingTransaction();
        transaction.setAttachment("legacy-name.txt");

        final PausingContainer container = new PausingContainer(
                tempDir.resolve("ledger.xml"), transaction);
        final XStreamTransactionDAO dao = new XStreamTransactionDAO(container);
        final UUID uuid = transaction.getUuid();

        final CountDownLatch checkedStarted = new CountDownLatch(1);
        final CountDownLatch checkedDone = new CountDownLatch(1);
        final AtomicReference<Throwable> checkedFailure = new AtomicReference<>();
        final Thread checkedWriter = new Thread(() -> {
            try {
                dao.updateTransactionAttachments(Map.of(uuid, "migrated-name.txt"));
            } catch (final Throwable e) {
                checkedFailure.set(e);
            } finally {
                checkedDone.countDown();
            }
        }, "checked-migration-writer");
        checkedWriter.start();

        assertTrue(container.durableEntered.await(5, TimeUnit.SECONDS),
                "checked writer must reach the durable commit while holding the commit lock");
        assertEquals("migrated-name.txt", transaction.getAttachment(),
                "checked writer must have mutated the reference before durable commit");

        final CountDownLatch ordinaryStarted = new CountDownLatch(1);
        final CountDownLatch ordinaryDone = new CountDownLatch(1);
        final AtomicReference<Throwable> ordinaryFailure = new AtomicReference<>();
        final Thread ordinaryWriter = new Thread(() -> {
            ordinaryStarted.countDown();
            try {
                dao.commitAndReset();
            } catch (final Throwable e) {
                ordinaryFailure.set(e);
            } finally {
                ordinaryDone.countDown();
            }
        }, "periodic-ordinary-writer");
        ordinaryWriter.start();
        assertTrue(ordinaryStarted.await(5, TimeUnit.SECONDS));

        assertFalse(ordinaryDone.await(200, TimeUnit.MILLISECONDS),
                "periodic writer must not publish interim references during checked commit");
        assertTrue(container.committedAttachments.isEmpty());

        container.allowDurableFailure.countDown();
        assertTrue(transaction.rollbackEntered.await(5, TimeUnit.SECONDS),
                "checked writer must enter rollback after the injected failure");
        assertFalse(ordinaryDone.await(200, TimeUnit.MILLISECONDS),
                "periodic writer must not run while the checked writer is still rolling back");
        assertTrue(container.committedAttachments.isEmpty());

        transaction.allowRollback.countDown();
        assertTrue(checkedDone.await(5, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, checkedFailure.get());
        assertNull(ordinaryFailure.get());

        assertTrue(ordinaryDone.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("legacy-name.txt"), container.committedAttachments,
                "ordinary writer may only publish the rolled-back legacy reference");
        assertEquals("legacy-name.txt", transaction.getAttachment());
    }

    private static final class PausingTransaction extends Transaction {
        private final CountDownLatch rollbackEntered = new CountDownLatch(1);
        private final CountDownLatch allowRollback = new CountDownLatch(1);
        private volatile boolean rollbackGateArmed;

        private void armRollbackGate() {
            rollbackGateArmed = true;
        }

        @Override
        public void setAttachment(final String attachment) {
            if (rollbackGateArmed) {
                rollbackGateArmed = false;
                rollbackEntered.countDown();
                try {
                    if (!allowRollback.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("timed out waiting to release rollback");
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted waiting to release rollback", e);
                }
            }
            super.setAttachment(attachment);
        }
    }

    private static final class PausingContainer extends XMLContainer {
        private final CountDownLatch durableEntered = new CountDownLatch(1);
        private final CountDownLatch allowDurableFailure = new CountDownLatch(1);
        private final List<String> committedAttachments = new CopyOnWriteArrayList<>();
        private final PausingTransaction transaction;
        private volatile boolean failDurably = true;

        private PausingContainer(final Path path, final PausingTransaction transaction) {
            super(path);
            this.transaction = transaction;
            objects.add(transaction);
        }

        @Override
        void commit() {
            committedAttachments.add(transaction.getAttachment());
        }

        @Override
        void commitDurably() throws IOException {
            durableEntered.countDown();
            try {
                if (!allowDurableFailure.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting to fail durable commit");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting to fail durable commit", e);
            }
            if (failDurably) {
                failDurably = false;
                transaction.armRollbackGate();
                throw new IOException("injected checked durable write failure");
            }
            committedAttachments.add(transaction.getAttachment());
        }
    }
}
