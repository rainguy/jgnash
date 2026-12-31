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
package jgnash.engine.jpa;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;

import jgnash.engine.Account;
import jgnash.engine.AccountType;
import jgnash.engine.DataStoreType;
import jgnash.engine.Engine;
import jgnash.engine.EngineFactory;
import jgnash.engine.Transaction;
import jgnash.engine.TransactionFactory;
import jgnash.engine.attachment.AttachmentMigration;
import jgnash.engine.attachment.AttachmentStore;
import jgnash.engine.remote.RemoteLimits;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JpaAttachmentDurabilityBarrierTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        JpaDatabasePaths.fileSync = JpaDatabasePaths::syncFileDurably;
        EngineFactory.closeEngine(EngineFactory.DEFAULT);
    }

    @Test
    void hsqldbFailedFlushRetainsMigrationJournalUntilConfirmed() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("hsql-flush-store"), limits);
        final Path root = store.ensureRoot();
        final String legacy = "caf\u00e9.txt";
        final String target = AttachmentMigration.migratedName(legacy, 128);
        Files.writeString(root.resolve(legacy), "hsql-data");
        final Path database = tempDir.resolve("hsql-flush-ledger" + JpaHsqlDataStore.FILE_EXT);
        final Path unrelated = tempDir.resolve("hsql-flush-ledger.notes.txt");
        Files.writeString(unrelated, "unrelated notes");
        final Engine engine = EngineFactory.bootLocalEngine(database.toString(), EngineFactory.DEFAULT,
                EngineFactory.EMPTY_PASSWORD, DataStoreType.HSQL_DATABASE);
        assertNotNull(engine);
        engine.setCreateBackups(false);
        final Account account = new Account(AccountType.BANK, engine.getDefaultCurrency());
        account.setName("durability-account");
        engine.addAccount(engine.getRootAccount(), account);
        final Transaction transaction = TransactionFactory.generateSingleEntryTransaction(account,
                BigDecimal.TEN, LocalDate.now(), "memo", "payee", "1");
        transaction.setAttachment(legacy);
        assertTrue(engine.addTransaction(transaction));

        JpaDatabasePaths.fileSync = file -> {
            throw new IOException("simulated HSQLDB flush failure");
        };
        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, engine));
        assertTrue(failure.getMessage().contains("journal retained"),
                "failed HSQLDB flush must report the retained journal: " + failure.getMessage());
        final Path journal = root.resolve(".jgnash-staging").resolve(".jgnash-migration-journal");
        assertTrue(Files.exists(journal),
                "HSQLDB flush failure must retain the migration journal");
        assertTrue(Files.exists(root.resolve(target)));

        JpaDatabasePaths.fileSync = JpaDatabasePaths::syncFileDurably;
        final Map<String, String> recovered = AttachmentMigration.migrate(store, engine);
        assertEquals(target, recovered.get(legacy));
        assertFalse(Files.exists(journal));
        assertEquals(target, engine.getTransactionByUuid(transaction.getUuid()).getAttachment());
        assertEquals("unrelated notes", Files.readString(unrelated),
                "durability barrier must not scan or remove unrelated files sharing the database prefix");
    }

    @Test
    void hsqldbBarrierRejectsIncompleteCheckpointArtifactsAndLogOnlyLayout() throws Exception {
        final Path dir = Files.createDirectories(tempDir.resolve("hsql-artifacts"));
        final Path base = dir.resolve("ledger");
        Files.writeString(dir.resolve("ledger.script"), "script");
        Files.writeString(dir.resolve("ledger.script.new"), "incomplete checkpoint");
        final IOException incomplete = assertThrows(IOException.class,
                () -> JpaDatabasePaths.syncHsqlDatabaseFiles("jdbc:hsqldb:file:" + base));
        assertTrue(incomplete.getMessage().contains(".script.new")
                        || incomplete.getMessage().contains("Incomplete"),
                "incomplete checkpoint artifact must reject the barrier: " + incomplete.getMessage());
        Files.delete(dir.resolve("ledger.script.new"));
        JpaDatabasePaths.syncHsqlDatabaseFiles("jdbc:hsqldb:file:" + base);

        Files.delete(dir.resolve("ledger.script"));
        Files.writeString(dir.resolve("ledger.log"), "log");
        final IOException logOnly = assertThrows(IOException.class,
                () -> JpaDatabasePaths.syncHsqlDatabaseFiles("jdbc:hsqldb:file:" + base));
        assertTrue(logOnly.getMessage().contains("No complete"),
                "a log file alone must not satisfy the main database artifact check: "
                        + logOnly.getMessage());
    }

    @Test
    void hsqldbBarrierIgnoresUnrelatedFilesSharingDatabasePrefix() throws Exception {
        final Path database = tempDir.resolve("hsql-healthy-ledger" + JpaHsqlDataStore.FILE_EXT);
        final Path unrelated = tempDir.resolve("hsql-healthy-ledger.notes.txt");
        Files.writeString(unrelated, "unrelated notes");
        final Engine engine = EngineFactory.bootLocalEngine(database.toString(), EngineFactory.DEFAULT,
                EngineFactory.EMPTY_PASSWORD, DataStoreType.HSQL_DATABASE);
        assertNotNull(engine);
        engine.setCreateBackups(false);
        final Account account = new Account(AccountType.BANK, engine.getDefaultCurrency());
        account.setName("healthy-account");
        engine.addAccount(engine.getRootAccount(), account);
        final Transaction transaction = TransactionFactory.generateSingleEntryTransaction(account,
                BigDecimal.ONE, LocalDate.now(), "memo", "payee", "1");
        assertTrue(engine.addTransaction(transaction));

        engine.confirmAttachmentReferencesDurable();
        assertEquals("unrelated notes", Files.readString(unrelated),
                "healthy HSQLDB durability barrier must ignore unrelated files");
        assertTrue(Files.exists(database), "HSQLDB durability barrier must locate the exact main file");
    }
}
