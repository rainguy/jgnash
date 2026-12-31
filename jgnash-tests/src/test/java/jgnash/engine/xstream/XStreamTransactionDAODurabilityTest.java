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
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.LinkedHashMap;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void closeEngineXmlCommitWaitsForInFlightBatchMutation() throws Exception {
        final MutationPauseTransaction first = new MutationPauseTransaction();
        first.setAttachment("legacy-one.txt");
        final MutationPauseTransaction second = new MutationPauseTransaction();
        second.setAttachment("legacy-two.txt");
        final CountDownLatch mutationEntered = new CountDownLatch(1);
        final CountDownLatch allowMutation = new CountDownLatch(1);
        second.enablePause("new-two.txt", mutationEntered, allowMutation);
        final ClosePausingContainer container = new ClosePausingContainer(
                tempDir.resolve("close-ledger.xml"), first, second);
        final XMLDataStore store = new XMLDataStore();
        setContainer(store, container);

        assertCloseCommitSerialized(store, container, first, second, mutationEntered, allowMutation);
    }

    @Test
    void closeEngineBinaryCommitWaitsForInFlightBatchMutation() throws Exception {
        final MutationPauseTransaction first = new MutationPauseTransaction();
        first.setAttachment("legacy-one.txt");
        final MutationPauseTransaction second = new MutationPauseTransaction();
        second.setAttachment("legacy-two.txt");
        final CountDownLatch mutationEntered = new CountDownLatch(1);
        final CountDownLatch allowMutation = new CountDownLatch(1);
        second.enablePause("new-two.txt", mutationEntered, allowMutation);
        final ClosePausingBinaryContainer container = new ClosePausingBinaryContainer(
                tempDir.resolve("close-ledger.bxds"), first, second);
        final BinaryXStreamDataStore store = new BinaryXStreamDataStore();
        setContainer(store, container);

        assertCloseCommitSerialized(store, container, first, second, mutationEntered, allowMutation);
    }

    private static void assertCloseCommitSerialized(final Object store,
                                                    final SnapshotSource container,
                                                    final MutationPauseTransaction first,
                                                    final MutationPauseTransaction second,
                                                    final CountDownLatch mutationEntered,
                                                    final CountDownLatch allowMutation)
            throws Exception {
        final XStreamTransactionDAO dao = new XStreamTransactionDAO(container.container());
        final Map<UUID, String> updates = new LinkedHashMap<>();
        updates.put(first.getUuid(), "new-one.txt");
        updates.put(second.getUuid(), "new-two.txt");

        final CountDownLatch batchDone = new CountDownLatch(1);
        final AtomicReference<Throwable> batchFailure = new AtomicReference<>();
        final Thread batchWriter = new Thread(() -> {
            try {
                dao.updateTransactionAttachments(updates);
            } catch (final Throwable e) {
                batchFailure.set(e);
            } finally {
                batchDone.countDown();
            }
        }, "close-race-batch-writer");
        batchWriter.start();
        assertTrue(mutationEntered.await(5, TimeUnit.SECONDS),
                "batch must pause after mutating the first reference");

        final CountDownLatch closeStarted = new CountDownLatch(1);
        final CountDownLatch closeDone = new CountDownLatch(1);
        final AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        final Thread closer = new Thread(() -> {
            closeStarted.countDown();
            try {
                if (store instanceof XMLDataStore xmlStore) {
                    xmlStore.closeEngine();
                } else {
                    ((BinaryXStreamDataStore) store).closeEngine();
                }
            } catch (final Throwable e) {
                closeFailure.set(e);
            } finally {
                closeDone.countDown();
            }
        }, "close-race-closer");
        closer.start();
        assertTrue(closeStarted.await(5, TimeUnit.SECONDS));
        assertFalse(closeDone.await(200, TimeUnit.MILLISECONDS),
                "closeEngine must wait for the checked batch before committing");
        assertTrue(container.snapshots().isEmpty(),
                "closeEngine commit must not observe the half-mutated batch");

        allowMutation.countDown();
        assertTrue(batchDone.await(5, TimeUnit.SECONDS));
        assertNull(batchFailure.get());
        assertTrue(closeDone.await(5, TimeUnit.SECONDS));
        assertNull(closeFailure.get());

        final List<List<String>> snapshots = container.snapshots();
        assertNotNull(snapshots);
        assertFalse(snapshots.isEmpty());
        for (final List<String> snapshot : snapshots) {
            assertEquals(List.of("new-one.txt", "new-two.txt"), snapshot,
                    "close and batch commits must only publish complete reference sets");
        }
    }

    @Test
    void delayedOrdinaryAndDurableWritersRejectClosedContainers() throws Exception {
        final MutationPauseTransaction xmlFirst = new MutationPauseTransaction();
        xmlFirst.setAttachment("legacy-one.txt");
        final MutationPauseTransaction xmlSecond = new MutationPauseTransaction();
        xmlSecond.setAttachment("legacy-two.txt");
        assertClosedContainerRejectsWrites(new ClosePausingContainer(
                tempDir.resolve("closed-ledger.xml"), xmlFirst, xmlSecond));

        final MutationPauseTransaction binaryFirst = new MutationPauseTransaction();
        binaryFirst.setAttachment("legacy-one.txt");
        final MutationPauseTransaction binarySecond = new MutationPauseTransaction();
        binarySecond.setAttachment("legacy-two.txt");
        assertClosedContainerRejectsWrites(new ClosePausingBinaryContainer(
                tempDir.resolve("closed-ledger.bxds"), binaryFirst, binarySecond));
    }

    @Test
    void closedWriterPreservesPendingAutosaveCountAfterReopen() throws Exception {
        final int previous = AbstractXStreamDAO.commitCount.get();
        try {
            final MutationPauseTransaction xmlFirst = new MutationPauseTransaction();
            final MutationPauseTransaction xmlSecond = new MutationPauseTransaction();
            assertClosedWriterPreservesPendingCount(new ClosePausingContainer(
                    tempDir.resolve("pending-count-ledger.xml"), xmlFirst, xmlSecond));

            final MutationPauseTransaction binaryFirst = new MutationPauseTransaction();
            final MutationPauseTransaction binarySecond = new MutationPauseTransaction();
            assertClosedWriterPreservesPendingCount(new ClosePausingBinaryContainer(
                    tempDir.resolve("pending-count-ledger.bxds"), binaryFirst, binarySecond));
        } finally {
            AbstractXStreamDAO.commitCount.set(previous);
        }
    }

    private static void assertClosedWriterPreservesPendingCount(final SnapshotSource source)
            throws Exception {
        final AbstractXStreamContainer container = source.container();
        final XStreamTransactionDAO dao = new XStreamTransactionDAO(container);
        container.commitAndClose();
        AbstractXStreamDAO.commitCount.set(2);
        dao.commitAndReset();
        assertEquals(2, AbstractXStreamDAO.commitCount.get(),
                "closed writer must not clear the reopened ledger pending autosave count");
    }

    private static void assertClosedContainerRejectsWrites(final SnapshotSource source) throws Exception {
        final AbstractXStreamContainer container = source.container();
        final XStreamTransactionDAO dao = new XStreamTransactionDAO(container);
        container.commitAndClose();
        final int snapshotsAfterClose = source.snapshots().size();
        assertEquals(1, snapshotsAfterClose, "close must commit the final state once");

        dao.commitAndReset();
        assertEquals(snapshotsAfterClose, source.snapshots().size(),
                "delayed ordinary writer must not rewrite a closed container");

        assertThrows(IOException.class, dao::commitAndResetDurably);
        assertEquals(snapshotsAfterClose, source.snapshots().size(),
                "durable writer must not rewrite a closed container");
    }

    private static void setContainer(final Object store, final Object container) throws Exception {
        final Field field = store.getClass().getDeclaredField("container");
        field.setAccessible(true);
        field.set(store, container);
    }

    private interface SnapshotSource {
        AbstractXStreamContainer container();

        List<List<String>> snapshots();
    }

    private static final class MutationPauseTransaction extends Transaction {
        private volatile String pauseValue;
        private volatile CountDownLatch gateEntered;
        private volatile CountDownLatch gateAllowed;

        private void enablePause(final String value, final CountDownLatch entered,
                                 final CountDownLatch allowed) {
            this.pauseValue = value;
            this.gateEntered = entered;
            this.gateAllowed = allowed;
        }

        @Override
        public void setAttachment(final String attachment) {
            final String target = pauseValue;
            if (target != null && target.equals(attachment) && gateEntered != null) {
                pauseValue = null;
                gateEntered.countDown();
                try {
                    if (!gateAllowed.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("timed out waiting to release batch mutation");
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted waiting to release batch mutation", e);
                }
            }
            super.setAttachment(attachment);
        }
    }

    private static final class ClosePausingContainer extends XMLContainer implements SnapshotSource {
        private final List<List<String>> snapshots = new CopyOnWriteArrayList<>();
        private final Transaction first;
        private final Transaction second;

        private ClosePausingContainer(final Path path, final Transaction first,
                                      final Transaction second) {
            super(path);
            this.first = first;
            this.second = second;
            objects.add(first);
            objects.add(second);
        }

        private void recordSnapshot() {
            snapshots.add(List.of(String.valueOf(first.getAttachment()),
                    String.valueOf(second.getAttachment())));
        }

        @Override
        void commit() {
            recordSnapshot();
        }

        @Override
        void commitDurably() {
            recordSnapshot();
        }

        @Override
        public AbstractXStreamContainer container() {
            return this;
        }

        @Override
        public List<List<String>> snapshots() {
            return snapshots;
        }
    }

    private static final class ClosePausingBinaryContainer extends BinaryContainer
            implements SnapshotSource {
        private final List<List<String>> snapshots = new CopyOnWriteArrayList<>();
        private final Transaction first;
        private final Transaction second;

        private ClosePausingBinaryContainer(final Path path, final Transaction first,
                                            final Transaction second) {
            super(path);
            this.first = first;
            this.second = second;
            objects.add(first);
            objects.add(second);
        }

        private void recordSnapshot() {
            snapshots.add(List.of(String.valueOf(first.getAttachment()),
                    String.valueOf(second.getAttachment())));
        }

        @Override
        void commit() {
            recordSnapshot();
        }

        @Override
        void commitDurably() {
            recordSnapshot();
        }

        @Override
        public AbstractXStreamContainer container() {
            return this;
        }

        @Override
        public List<List<String>> snapshots() {
            return snapshots;
        }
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
