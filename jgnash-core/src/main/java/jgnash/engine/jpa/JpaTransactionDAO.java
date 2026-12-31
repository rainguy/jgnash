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
package jgnash.engine.jpa;

import java.io.IOException;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.persistence.EntityManager;
import javax.persistence.TypedQuery;

import org.hibernate.Session;

import jgnash.engine.Transaction;
import jgnash.engine.dao.TransactionDAO;

/**
 * Transaction DAO.
 *
 * @author Craig Cavanaugh
 */
class JpaTransactionDAO extends AbstractJpaDAO implements TransactionDAO {

    private static final Logger logger = Logger.getLogger(JpaTransactionDAO.class.getName());

    JpaTransactionDAO(final EntityManager entityManager, final boolean isRemote) {
        super(entityManager, isRemote);
        logger.setLevel(Level.ALL);
    }

    /*
     * @see jgnash.engine.dao.TransactionDAO#getTransactions()
     */
    @Override
    public List<Transaction> getTransactions() {
        return query(Transaction.class);
    }

    /*
     * @see jgnash.engine.TransactionDAO#addTransaction(jgnash.engine.Transaction)
     */
    @Override
    public synchronized boolean addTransaction(final Transaction transaction) {
        boolean result = false;

        try {
            final Future<Boolean> future = executorService.submit(() -> {
                emLock.lock();

                try {
                    em.getTransaction().begin();

                    em.persist(transaction);
                    transaction.getAccounts().forEach(em::persist);

                    em.getTransaction().commit();

                    dirtyFlag.set(true);

                    return true;
                } finally {
                    emLock.unlock();
                }
            });

            result = future.get();  // block and return
        } catch (final InterruptedException | ExecutionException e) {
            logger.log(Level.SEVERE, e.getLocalizedMessage(), e);
        }

        return result;
    }

    @Override
    public Transaction getTransactionByUuid(final UUID uuid) {
        return getObjectByUuid(Transaction.class, uuid);
    }

    /*
     * @see jgnash.engine.TransactionDAO#removeTransaction(jgnash.engine.Transaction)
     */
    @Override
    public synchronized boolean removeTransaction(final Transaction transaction) {
        boolean result = false;

        try {
            final Future<Boolean> future = executorService.submit(() -> {
                emLock.lock();

                try {
                    em.getTransaction().begin();

                    // look at accounts this transaction impacted and update the accounts
                    transaction.getAccounts().forEach(em::persist);

                    em.persist(transaction);    // saved, removed with the trash
                    em.getTransaction().commit();

                    dirtyFlag.set(true);

                    return true;
                } finally {
                    emLock.unlock();
                }
            });

            result = future.get();  // block and return
        } catch (final InterruptedException | ExecutionException e) {
            logger.log(Level.SEVERE, e.getLocalizedMessage(), e);
        }

        return result;
    }

    @Override
    public void updateTransactionAttachments(final Map<UUID, String> attachments) throws IOException {
        if (attachments == null || attachments.isEmpty()) {
            return;
        }
        emLock.lock();
        try {
            em.getTransaction().begin();
            try {
                for (final Map.Entry<UUID, String> entry : attachments.entrySet()) {
                    final Transaction transaction = em.find(Transaction.class, entry.getKey());
                    if (transaction == null) {
                        throw new IOException("Unable to update missing transaction attachment reference: "
                                + entry.getKey());
                    }
                    transaction.setAttachment(entry.getValue());
                }
                em.getTransaction().commit();
                dirtyFlag.set(true);
            } catch (final IOException e) {
                if (em.getTransaction().isActive()) {
                    em.getTransaction().rollback();
                }
                throw e;
            } catch (final RuntimeException e) {
                if (em.getTransaction().isActive()) {
                    em.getTransaction().rollback();
                }
                throw new IOException("Unable to commit attachment reference migration", e);
            }
        } catch (final RuntimeException e) {
            throw new IOException("Unable to begin attachment reference migration", e);
        } finally {
            emLock.unlock();
        }
    }

    @Override
    public void confirmAttachmentReferencesDurable() throws IOException {
        emLock.lock();
        try {
            if (em.getTransaction().isActive()) {
                throw new IOException("Cannot confirm attachment reference durability during an active transaction");
            }
            final Session session;
            try {
                session = em.unwrap(Session.class);
            } catch (final RuntimeException e) {
                throw new IOException("Unable to access JDBC session for attachment durability barrier", e);
            }
            if (session == null) {
                throw new IOException("JPA provider did not expose a JDBC session for attachment durability barrier");
            }
            final AtomicReference<SQLException> sqlFailure = new AtomicReference<>();
            final AtomicReference<String> hsqlUrl = new AtomicReference<>();
            try {
                session.doWork(connection -> {
                    try {
                        final String product = connection.getMetaData().getDatabaseProductName();
                        final String barrier;
                        if (product != null && product.toUpperCase(Locale.ROOT).contains("HSQL")) {
                            barrier = "CHECKPOINT";
                            hsqlUrl.set(connection.getMetaData().getURL());
                        } else if (product != null && product.toUpperCase(Locale.ROOT).contains("H2")) {
                            barrier = "CHECKPOINT SYNC";
                        } else {
                            throw new SQLException("Unsupported database durability barrier product: " + product);
                        }
                        try (Statement statement = connection.createStatement()) {
                            statement.execute(barrier);
                        }
                    } catch (final SQLException e) {
                        sqlFailure.set(e);
                        throw e;
                    }
                });
            } catch (final RuntimeException e) {
                final SQLException failure = sqlFailure.get();
                throw new IOException("Unable to confirm durable attachment reference commit", failure != null ? failure : e);
            }
            final SQLException failure = sqlFailure.get();
            if (failure != null) {
                throw new IOException("Unable to confirm durable attachment reference commit", failure);
            }
            if (hsqlUrl.get() != null) {
                // HSQLDB's CHECKPOINT writer logs and swallows force IOException failures, so
                // confirm durability directly against the database files before returning.
                JpaDatabasePaths.syncHsqlDatabaseFiles(hsqlUrl.get());
            }
        } catch (final RuntimeException e) {
            throw new IOException("Unable to confirm durable attachment reference commit", e);
        } finally {
            emLock.unlock();
        }
    }

    @Override
    public List<Transaction> getTransactionsWithAttachmentsChecked() throws IOException {
        emLock.lock();
        try {
            final TypedQuery<Transaction> q = em
                    .createQuery("SELECT t FROM Transaction t WHERE t.markedForRemoval = false AND t.attachment is not null",
                            Transaction.class);
            return new ArrayList<>(q.getResultList());
        } catch (final RuntimeException e) {
            throw new IOException("Unable to read stored attachment references", e);
        } finally {
            emLock.unlock();
        }
    }

    @Override
    public List<Transaction> getTransactionsWithAttachments() {
        List<Transaction> transactionList = Collections.emptyList();

        try {
            final Future<List<Transaction>> future = executorService.submit(() -> {
                emLock.lock();

                try {
                    final TypedQuery<Transaction> q = em
                            .createQuery("SELECT t FROM Transaction t WHERE t.markedForRemoval = false AND t.attachment is not null",
                                    Transaction.class);

                    return new ArrayList<>(q.getResultList());
                } finally {
                    emLock.unlock();
                }
            });

            transactionList = future.get(); // block and return
        } catch (final InterruptedException | ExecutionException e) {
            logger.log(Level.SEVERE, e.getLocalizedMessage(), e);
        }

        return transactionList;
    }
}
