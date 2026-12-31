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
package jgnash.engine.xstream;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import jgnash.engine.Transaction;
import jgnash.engine.dao.TransactionDAO;

/**
 * Transaction XML DAO.
 *
 * @author Craig Cavanaugh
 */
class XStreamTransactionDAO extends AbstractXStreamDAO implements TransactionDAO {

    XStreamTransactionDAO(final AbstractXStreamContainer container) {
        super(container);
    }

    @Override
    public List<Transaction> getTransactions() {
        return stripMarkedForRemoval(container.query(Transaction.class));
    }

    @Override
    public boolean addTransaction(final Transaction transaction) {
        container.set(transaction);
        commit();

        return true;
    }

    @Override
    public Transaction getTransactionByUuid(final UUID uuid) {
        return getObjectByUuid(Transaction.class, uuid);
    }

    @Override
    public boolean removeTransaction(final Transaction transaction) {
        commit();
        return true;
    }

    @Override
    public void updateTransactionAttachments(final Map<UUID, String> attachments) throws IOException {
        if (attachments == null || attachments.isEmpty()) {
            return;
        }
        // Hold the shared commit lock across mutation, publication, and rollback so the ordinary
        // periodic writer cannot observe and persist an interim reference batch.
        commitLock.lock();
        try {
            final Map<Transaction, String> originals = new LinkedHashMap<>();
            try {
                // Fail closed before mutating in-memory state when the store has already been closed.
                container.ensureOpen();
                for (final Map.Entry<UUID, String> entry : attachments.entrySet()) {
                    final Transaction transaction = getObjectByUuid(Transaction.class, entry.getKey());
                    if (transaction == null) {
                        throw new IOException("Unable to update missing transaction attachment reference: "
                                + entry.getKey());
                    }
                    originals.putIfAbsent(transaction, transaction.getAttachment());
                    transaction.setAttachment(entry.getValue());
                }
                // The migration batch must itself traverse the checked atomic write path so a crash
                // or flush failure cannot damage the only ledger before the durability barrier runs.
                commitCount.set(0);
                container.commitDurably();
            } catch (final RuntimeException e) {
                for (final Map.Entry<Transaction, String> original : originals.entrySet()) {
                    original.getKey().setAttachment(original.getValue());
                }
                throw new IOException("Unable to commit attachment reference migration", e);
            } catch (final IOException e) {
                // A failure after the atomic replacement published the batch has changed the ledger
                // already; keep memory consistent with the published state instead of claiming the
                // batch was rolled back, while still reporting that durability is unconfirmed.
                if (!(e instanceof AbstractXStreamContainer.DurableCommitException durable
                        && durable.isPublished())) {
                    for (final Map.Entry<Transaction, String> original : originals.entrySet()) {
                        original.getKey().setAttachment(original.getValue());
                    }
                }
                throw e;
            }
        } finally {
            commitLock.unlock();
        }
    }

    @Override
    public void confirmAttachmentReferencesDurable() throws IOException {
        commitDurably();
    }

    @Override
    public List<Transaction> getTransactionsWithAttachmentsChecked() throws IOException {
        try {
            return new ArrayList<>(container.query(Transaction.class).parallelStream()
                    .filter(transaction -> !transaction.isMarkedForRemoval()
                            && transaction.getAttachment() != null)
                    .collect(Collectors.toList()));
        } catch (final RuntimeException e) {
            throw new IOException("Unable to read stored attachment references", e);
        }
    }

    @Override
    public List<Transaction> getTransactionsWithAttachments() {
        return container.query(Transaction.class).parallelStream()
                .filter(transaction -> !transaction.isMarkedForRemoval() && transaction.getAttachment() != null)
                .collect(Collectors.toList());
    }
}
