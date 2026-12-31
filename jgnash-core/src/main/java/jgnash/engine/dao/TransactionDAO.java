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
package jgnash.engine.dao;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jgnash.engine.Transaction;

/**
 * Transaction DAO Interface.
 *
 * @author Craig Cavanaugh
 */
public interface TransactionDAO extends DAO {

    /**
     * Returns a list of transactions.
     *
     * @return List of transactions
     */
    List<Transaction> getTransactions();

    boolean addTransaction(Transaction transaction);

    Transaction getTransactionByUuid(final UUID uuid);

    boolean removeTransaction(Transaction transaction);

    /**
     * Returns a list of transactions with external links.
     *
     * @return List of transactions
     */
    List<Transaction> getTransactionsWithAttachments();

    /**
     * Returns transactions with stored attachment references, propagating storage failures
     * instead of treating them as an empty result. Used by recoverable attachment migration.
     *
     * @return List of transactions with attachments
     * @throws IOException if the stored references cannot be read
     */
    List<Transaction> getTransactionsWithAttachmentsChecked() throws IOException;

    /**
     * Commits attachment reference replacements as one batch with a known outcome. Either all
     * references are updated or the batch fails without a partial commit.
     *
     * @param attachments transaction UUID to replacement attachment file name
     * @throws IOException if any reference is missing or the batch cannot be committed
     */
    void updateTransactionAttachments(final Map<UUID, String> attachments) throws IOException;

    /**
     * Blocks until previously committed attachment reference updates are durable in the
     * backing store's on-disk representation. Used as the migration commit barrier before
     * deleting the recovery journal.
     *
     * @throws IOException if database durability cannot be confirmed
     */
    void confirmAttachmentReferencesDurable() throws IOException;

}