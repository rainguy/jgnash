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
package jgnash.engine.attachment;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDate;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import jgnash.engine.Account;
import jgnash.engine.AccountType;
import jgnash.engine.DataStoreType;
import jgnash.engine.Engine;
import jgnash.engine.EngineFactory;
import jgnash.engine.Transaction;
import jgnash.engine.TransactionFactory;
import jgnash.engine.jpa.JpaH2DataStore;
import jgnash.engine.jpa.JpaHsqlDataStore;
import jgnash.engine.remote.RemoteLimits;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AttachmentMigrationSecurityTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        EngineFactory.closeEngine(EngineFactory.DEFAULT);
    }

    private static RemoteLimits limits() {
        return RemoteLimits.builder()
                .maxAttachmentBytes(1024)
                .maxAttachmentPathBytes(128)
                .build();
    }

    private static final class LedgerContext {
        private final Engine engine;
        private final Transaction first;
        private final Transaction second;
        private final Transaction valid;

        private LedgerContext(final Engine engine, final Transaction first,
                              final Transaction second, final Transaction valid) {
            this.engine = engine;
            this.first = first;
            this.second = second;
            this.valid = valid;
        }
    }

    private LedgerContext createLedger(final String name, final String firstAttachment,
                                       final String secondAttachment) throws Exception {
        final Path database = tempDir.resolve(name + JpaH2DataStore.H2_FILE_EXT);
        final Engine engine = EngineFactory.bootLocalEngine(database.toString(), EngineFactory.DEFAULT,
                EngineFactory.EMPTY_PASSWORD, DataStoreType.H2_DATABASE);
        assertNotNull(engine);
        return populateLedger(engine, firstAttachment, secondAttachment);
    }

    private LedgerContext populateLedger(final Engine engine, final String firstAttachment,
                                         final String secondAttachment) throws Exception {
        engine.setCreateBackups(false);

        final Account account = new Account(AccountType.BANK, engine.getDefaultCurrency());
        account.setName("migration-account");
        engine.addAccount(engine.getRootAccount(), account);

        final Transaction first = TransactionFactory.generateSingleEntryTransaction(account, BigDecimal.TEN,
                LocalDate.now(), "memo", "payee", "1");
        first.setAttachment(firstAttachment);
        assertTrue(engine.addTransaction(first));

        final Transaction second = TransactionFactory.generateSingleEntryTransaction(account, BigDecimal.ONE,
                LocalDate.now(), "memo", "payee", "2");
        second.setAttachment(secondAttachment);
        assertTrue(engine.addTransaction(second));

        final Transaction valid = TransactionFactory.generateSingleEntryTransaction(account, BigDecimal.ZERO,
                LocalDate.now(), "memo", "payee", "3");
        valid.setAttachment("valid-attachment.txt");
        assertTrue(engine.addTransaction(valid));
        return new LedgerContext(engine, first, second, valid);
    }

    @Test
    void upgradedLedgerLegacyAttachmentNamesMigrateFilesAndStoredReferences() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-root"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("r\u00e9sum\u00e9.pdf"), "resume-data");
        Files.writeString(root.resolve("caf\u00e9.txt"), "cafe-data");
        Files.writeString(root.resolve("valid-attachment.txt"), "valid-data");

        final LedgerContext ledger = createLedger("migration-ledger", "r\u00e9sum\u00e9.pdf", "caf\u00e9.txt");
        final Map<String, String> mapping = AttachmentMigration.migrate(store, ledger.engine);

        assertEquals(2, mapping.size());
        for (final Map.Entry<String, String> entry : mapping.entrySet()) {
            AttachmentStore.validateFileName(entry.getValue(), 128);
            assertFalse(Files.exists(root.resolve(entry.getKey())),
                    "legacy filename must be moved away: " + entry.getKey());
            assertTrue(Files.isRegularFile(root.resolve(entry.getValue())),
                    "migrated attachment must exist: " + entry.getValue());
        }
        assertEquals("resume-data", Files.readString(root.resolve(mapping.get("r\u00e9sum\u00e9.pdf"))));
        assertEquals("cafe-data", Files.readString(root.resolve(mapping.get("caf\u00e9.txt"))));
        assertEquals("valid-data", Files.readString(root.resolve("valid-attachment.txt")));

        assertEquals(mapping.get("r\u00e9sum\u00e9.pdf"),
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
        assertEquals(mapping.get("caf\u00e9.txt"),
                ledger.engine.getTransactionByUuid(ledger.second.getUuid()).getAttachment());
        assertEquals("valid-attachment.txt",
                ledger.engine.getTransactionByUuid(ledger.valid.getUuid()).getAttachment());

        // Re-running the migration on the upgraded ledger is a no-op.
        assertTrue(AttachmentMigration.migrate(store, ledger.engine).isEmpty());
    }

    @Test
    void interruptedMigrationWithJournalResumesAfterPartialMove() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-resume"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("r\u00e9sum\u00e9.pdf"), "resume-data");
        Files.writeString(root.resolve("caf\u00e9.txt"), "cafe-data");
        Files.writeString(root.resolve("valid-attachment.txt"), "valid-data");

        final LedgerContext ledger = createLedger("resume-ledger", "r\u00e9sum\u00e9.pdf", "caf\u00e9.txt");
        final Map<String, String> mapping = new LinkedHashMap<>();
        final String resumeTarget = AttachmentMigration.migratedName("r\u00e9sum\u00e9.pdf", 128);
        final String cafeTarget = AttachmentMigration.migratedName("caf\u00e9.txt", 128);
        mapping.put("r\u00e9sum\u00e9.pdf", resumeTarget);
        mapping.put("caf\u00e9.txt", cafeTarget);
        final Path journal = AttachmentMigration.journalPath(root);
        AttachmentMigration.writeJournal(journal, mapping);
        Files.move(root.resolve("r\u00e9sum\u00e9.pdf"), root.resolve(resumeTarget),
                StandardCopyOption.ATOMIC_MOVE);

        Thread.currentThread().interrupt();
        try {
            final IOException interrupted = assertThrows(IOException.class,
                    () -> AttachmentMigration.migrate(store, ledger.engine));
            assertTrue(interrupted.getMessage().contains("interrupted"),
                    "interruption error must identify the retained journal: " + interrupted.getMessage());
            assertTrue(Files.exists(journal), "interrupted migration must retain its recovery journal");
            assertTrue(Files.exists(root.resolve(resumeTarget)),
                    "already moved attachment must stay at its portable name");
            assertTrue(Files.exists(root.resolve("caf\u00e9.txt")),
                    "not yet moved attachment must stay at its legacy name");
        } finally {
            Thread.interrupted();
        }
        assertEquals("r\u00e9sum\u00e9.pdf",
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment(),
                "references must remain unchanged while migration is incomplete");

        final Map<String, String> recovered = AttachmentMigration.migrate(store, ledger.engine);
        assertEquals(mapping, recovered);
        assertFalse(Files.exists(journal), "successful recovery must remove the journal");
        assertFalse(Files.exists(root.resolve("r\u00e9sum\u00e9.pdf")));
        assertFalse(Files.exists(root.resolve("caf\u00e9.txt")));
        assertEquals("resume-data", Files.readString(root.resolve(resumeTarget)));
        assertEquals("cafe-data", Files.readString(root.resolve(cafeTarget)));
        assertEquals(resumeTarget,
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
        assertEquals(cafeTarget,
                ledger.engine.getTransactionByUuid(ledger.second.getUuid()).getAttachment());
    }

    @Test
    void invalidMigrationJournalAndReferenceScanFailureFailClosed() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-invalid-journal"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("r\u00e9sum\u00e9.pdf"), "legacy-data");
        final LedgerContext ledger = createLedger("invalid-journal-ledger", "r\u00e9sum\u00e9.pdf",
                "valid-attachment.txt");
        final Path journal = AttachmentMigration.journalPath(root);
        Files.writeString(journal, "NOT-A-VALID-JOURNAL\n");
        final IOException invalid = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(invalid.getMessage().contains("journal"),
                "invalid journal failure must be actionable: " + invalid.getMessage());
        assertTrue(Files.exists(journal), "an invalid journal must be retained for operator inspection");
        assertTrue(Files.exists(root.resolve("r\u00e9sum\u00e9.pdf")));
        assertEquals("r\u00e9sum\u00e9.pdf",
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());

        final AttachmentStore closedStore = new AttachmentStore(tempDir.resolve("migration-closed-engine"), limits());
        final Path closedRoot = closedStore.ensureRoot();
        Files.writeString(closedRoot.resolve("caf\u00e9.txt"), "closed-data");
        final LedgerContext closedLedger = createLedger("closed-engine-ledger", "caf\u00e9.txt",
                "valid-attachment.txt");
        EngineFactory.closeEngine(EngineFactory.DEFAULT);
        final IOException scanFailure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(closedStore, closedLedger.engine));
        assertTrue(scanFailure.getMessage().contains("journal")
                        || scanFailure.getMessage().contains("stored attachment references")
                        || scanFailure.getMessage().contains("closed"),
                "reference scan failure must fail closed: " + scanFailure.getMessage());
        assertTrue(Files.exists(closedRoot.resolve("caf\u00e9.txt")),
                "a failed reference scan must not move legacy files");
    }

    private static void writeRawJournal(final Path journal, final Map<String, String> mapping)
            throws IOException {
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        final StringBuilder builder = new StringBuilder("JGNASH-ATTACHMENT-MIGRATION/1\n");
        for (final Map.Entry<String, String> entry : mapping.entrySet()) {
            builder.append(encoder.encodeToString(entry.getKey().getBytes(StandardCharsets.UTF_8)))
                    .append(' ')
                    .append(encoder.encodeToString(entry.getValue().getBytes(StandardCharsets.UTF_8)))
                    .append('\n');
        }
        Files.writeString(journal, builder.toString());
    }

    @Test
    void migrationJournalCannotRewriteAlreadyPortableAttachment() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-invalid-portable"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("valid-attachment.txt"), "portable-data");
        final LedgerContext ledger = createLedger("invalid-portable-ledger", "valid-attachment.txt",
                "valid-attachment.txt");
        final String forgedTarget = AttachmentMigration.migratedName("valid-attachment.txt", 128);
        final Map<String, String> forged = new LinkedHashMap<>();
        forged.put("valid-attachment.txt", forgedTarget);
        final Path journal = AttachmentMigration.journalPath(root);
        writeRawJournal(journal, forged);

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(failure.getMessage().contains("portable"),
                "recovery must reject journal rows that rewrite already-portable names: " + failure.getMessage());
        assertTrue(Files.exists(journal), "invalid journal must be retained for operator inspection");
        assertTrue(Files.exists(root.resolve("valid-attachment.txt")));
        assertFalse(Files.exists(root.resolve(forgedTarget)),
                "invalid journal recovery must not rename portable attachments");
        assertEquals("valid-attachment.txt",
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
    }

    @Test
    void migrationJournalRejectsNonDeterministicTargetBeforeRename() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-invalid-target"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("r\u00e9sum\u00e9.pdf"), "legacy-data");
        final LedgerContext ledger = createLedger("invalid-target-ledger", "r\u00e9sum\u00e9.pdf",
                "valid-attachment.txt");
        final Map<String, String> forged = new LinkedHashMap<>();
        forged.put("r\u00e9sum\u00e9.pdf", "arbitrary-portable-target.txt");
        final Path journal = AttachmentMigration.journalPath(root);
        writeRawJournal(journal, forged);

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(failure.getMessage().contains("mismatch"),
                "recovery must reject non-deterministic journal targets: " + failure.getMessage());
        assertTrue(Files.exists(journal));
        assertTrue(Files.exists(root.resolve("r\u00e9sum\u00e9.pdf")));
        assertFalse(Files.exists(root.resolve("arbitrary-portable-target.txt")));
        assertEquals("r\u00e9sum\u00e9.pdf",
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
    }

    @Test
    void batchReferenceUpdateFailureRollsBackAllReferences() throws Exception {
        final LedgerContext ledger = createLedger("batch-rollback-ledger", "first.txt", "second.txt");
        final Map<UUID, String> updates = new LinkedHashMap<>();
        updates.put(ledger.first.getUuid(), "updated-first.txt");
        updates.put(UUID.randomUUID(), "missing-transaction.txt");
        assertThrows(IOException.class,
                () -> ledger.engine.updateTransactionAttachments(updates));
        assertEquals("first.txt",
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment(),
                "a failed batch reference update must roll back earlier updates");
    }


    @Test
    void legacyAliasSharingPortableAttachmentIsRejectedBeforeRename() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-alias"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("receipt.pdf"), "shared-data");
        final LedgerContext ledger = createLedger("alias-ledger", "./receipt.pdf", "receipt.pdf");
        final String legacyTarget = AttachmentMigration.migratedName("./receipt.pdf", 128);

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(failure.getMessage().contains("collision"),
                "alias rejection must be actionable: " + failure.getMessage());
        assertFalse(Files.exists(AttachmentMigration.journalPath(root)),
                "alias rejection must fail before writing a migration journal");
        assertTrue(Files.exists(root.resolve("receipt.pdf")),
                "shared source attachment must not be moved");
        assertFalse(Files.exists(root.resolve(legacyTarget)),
                "rejected alias migration must not rename the shared file");
        assertEquals("./receipt.pdf",
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
        assertEquals("receipt.pdf",
                ledger.engine.getTransactionByUuid(ledger.second.getUuid()).getAttachment());
    }

    @Test
    void failedDurabilityBarrierRetainsJournalUntilConfirmed() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-barrier"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("r\u00e9sum\u00e9.pdf"), "resume-data");
        Files.writeString(root.resolve("valid-attachment.txt"), "valid-data");
        final LedgerContext ledger = createLedger("barrier-ledger", "r\u00e9sum\u00e9.pdf",
                "valid-attachment.txt");
        final String target = AttachmentMigration.migratedName("r\u00e9sum\u00e9.pdf", 128);

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine, () -> {
                    throw new IOException("simulated database durability failure");
                }));
        assertTrue(failure.getMessage().contains("journal retained"),
                "durability failure must report the retained journal: " + failure.getMessage());
        assertTrue(Files.exists(AttachmentMigration.journalPath(root)),
                "migration journal must stay until database durability is confirmed");
        assertTrue(Files.exists(root.resolve(target)));
        assertEquals(target,
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());

        final Map<String, String> recovered = AttachmentMigration.migrate(store, ledger.engine);
        assertEquals(target, recovered.get("r\u00e9sum\u00e9.pdf"));
        assertFalse(Files.exists(AttachmentMigration.journalPath(root)),
                "successful barrier confirmation must remove the recovery journal");
    }

    @Test
    void migrationDestinationAlreadyReferencedByAnotherTransactionIsRejected() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-target-ref"), limits());
        final Path root = store.ensureRoot();
        final String legacy = "r\u00e9sum\u00e9.pdf";
        final String target = AttachmentMigration.migratedName(legacy, 128);
        Files.writeString(root.resolve(legacy), "legacy-data");
        final LedgerContext ledger = createLedger("target-ref-ledger", legacy, target);

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(failure.getMessage().contains("collision")
                        || failure.getMessage().contains("already references"),
                "existing destination reference must be rejected: " + failure.getMessage());
        assertFalse(Files.exists(AttachmentMigration.journalPath(root)),
                "destination reference rejection must occur before writing a journal");
        assertTrue(Files.exists(root.resolve(legacy)));
        assertFalse(Files.exists(root.resolve(target)),
                "rejected migration must not place a different attachment at the referenced target");
        assertEquals(legacy,
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
        assertEquals(target,
                ledger.engine.getTransactionByUuid(ledger.second.getUuid()).getAttachment());
    }

    @Test
    void journalRecoveryWithAlreadyCommittedTargetReferencesCompletes() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-target-recovery"), limits());
        final Path root = store.ensureRoot();
        final String legacy = "r\u00e9sum\u00e9.pdf";
        final String target = AttachmentMigration.migratedName(legacy, 128);
        Files.writeString(root.resolve(target), "recovered-data");
        final LedgerContext ledger = createLedger("target-recovery-ledger", legacy, "valid-attachment.txt");
        final Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put(legacy, target);
        AttachmentMigration.writeJournal(AttachmentMigration.journalPath(root), mapping);
        ledger.engine.updateTransactionAttachments(Map.of(ledger.first.getUuid(), target));

        final Map<String, String> recovered = AttachmentMigration.migrate(store, ledger.engine);
        assertEquals(target, recovered.get(legacy));
        assertFalse(Files.exists(AttachmentMigration.journalPath(root)));
        assertTrue(Files.exists(root.resolve(target)));
        assertFalse(Files.exists(root.resolve(legacy)));
        assertEquals(target,
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
    }

    @Test
    void xstreamFailedDurableFlushRetainsJournalUntilConfirmed() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"));
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-xml-flush"), limits());
        final Path root = store.ensureRoot();
        final String legacy = "caf\u00e9.txt";
        final String target = AttachmentMigration.migratedName(legacy, 128);
        Files.writeString(root.resolve(legacy), "xml-data");
        final Path ledgerDir = Files.createDirectories(tempDir.resolve("xml-flush-ledger"));
        final Path database = ledgerDir.resolve("flush-failure.xml");
        final Engine engine = EngineFactory.bootLocalEngine(database.toString(), EngineFactory.DEFAULT,
                EngineFactory.EMPTY_PASSWORD, DataStoreType.XML);
        assertNotNull(engine);
        final LedgerContext ledger = populateLedger(engine, legacy, "valid-attachment.txt");
        try {
            Files.setPosixFilePermissions(ledgerDir, PosixFilePermissions.fromString("r-x------"));
            final IOException failure = assertThrows(IOException.class,
                    () -> AttachmentMigration.migrate(store, ledger.engine));
            assertTrue(failure.getMessage().contains("journal retained"),
                    "failed XStream durability flush must report the retained journal: "
                            + failure.getMessage());
            assertTrue(Files.exists(AttachmentMigration.journalPath(root)),
                    "migration journal must remain when the checked XStream flush fails");
            assertTrue(Files.exists(root.resolve(target)));
            assertFalse(Files.exists(root.resolve(legacy)));
        } finally {
            Files.setPosixFilePermissions(ledgerDir, PosixFilePermissions.fromString("rwx------"));
        }
        final Map<String, String> recovered = AttachmentMigration.migrate(store, ledger.engine);
        assertEquals(target, recovered.get(legacy));
        assertFalse(Files.exists(AttachmentMigration.journalPath(root)));
        assertEquals(target,
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
    }

    @Test
    void closedXStreamStoresRejectDurabilityBarrierWithoutRewriting() throws Exception {
        for (final DataStoreType type : new DataStoreType[]{DataStoreType.XML, DataStoreType.BINARY_XSTREAM}) {
            final Path ledgerDir = Files.createDirectories(tempDir.resolve("closed-" + type.name().toLowerCase()));
            final Path database = ledgerDir.resolve("closed." + type.getDataStore().getFileExt());
            final Engine engine = EngineFactory.bootLocalEngine(database.toString(), EngineFactory.DEFAULT,
                    EngineFactory.EMPTY_PASSWORD, type);
            assertNotNull(engine);
            final LedgerContext ledger = populateLedger(engine, "first.txt", "second.txt");
            EngineFactory.closeEngine(EngineFactory.DEFAULT);
            final byte[] before = Files.readAllBytes(database);
            final IOException failure = assertThrows(IOException.class,
                    ledger.engine::confirmAttachmentReferencesDurable);
            assertTrue(failure.getMessage().contains("closed"),
                    "closed store durability barrier must fail closed: " + failure.getMessage());
            assertArrayEquals(before, Files.readAllBytes(database),
                    "closed store durability barrier must not rewrite the ledger: " + type);
        }
    }

    @Test
    void closedXStreamStoresRejectAttachmentBatchUpdateWithoutRewriting() throws Exception {
        for (final DataStoreType type : new DataStoreType[]{DataStoreType.XML, DataStoreType.BINARY_XSTREAM}) {
            final Path ledgerDir = Files.createDirectories(tempDir.resolve("closed-batch-"
                    + type.name().toLowerCase()));
            final Path database = ledgerDir.resolve("closed-batch." + type.getDataStore().getFileExt());
            final Engine engine = EngineFactory.bootLocalEngine(database.toString(), EngineFactory.DEFAULT,
                    EngineFactory.EMPTY_PASSWORD, type);
            assertNotNull(engine);
            final LedgerContext ledger = populateLedger(engine, "first.txt", "second.txt");
            EngineFactory.closeEngine(EngineFactory.DEFAULT);
            final byte[] before = Files.readAllBytes(database);
            final IOException failure = assertThrows(IOException.class,
                    () -> ledger.engine.updateTransactionAttachments(
                            Map.of(ledger.first.getUuid(), "updated-first.txt")));
            assertTrue(failure.getMessage().contains("closed"),
                    "closed store batch update must fail closed: " + failure.getMessage());
            assertArrayEquals(before, Files.readAllBytes(database),
                    "closed store batch update must not rewrite the ledger: " + type);
            assertEquals("first.txt", ledger.first.getAttachment(),
                    "rejected batch update must not mutate in-memory references: " + type);
        }
    }

    @Test
    void recoveryRejectsMixedLegacyAndMigratedReferences() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-mixed-refs"), limits());
        final Path root = store.ensureRoot();
        final String firstLegacy = "r\u00e9sum\u00e9.pdf";
        final String secondLegacy = "caf\u00e9.txt";
        final String firstTarget = AttachmentMigration.migratedName(firstLegacy, 128);
        final String secondTarget = AttachmentMigration.migratedName(secondLegacy, 128);
        Files.writeString(root.resolve(firstTarget), "resume-data");
        Files.writeString(root.resolve(secondTarget), "cafe-data");
        final LedgerContext ledger = createLedger("mixed-refs-ledger", firstLegacy, secondLegacy);
        final Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put(firstLegacy, firstTarget);
        mapping.put(secondLegacy, secondTarget);
        final Path journal = AttachmentMigration.journalPath(root);
        AttachmentMigration.writeJournal(journal, mapping);
        ledger.engine.updateTransactionAttachments(Map.of(ledger.first.getUuid(), firstTarget));

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(failure.getMessage().contains("mix") || failure.getMessage().contains("inconsistent"),
                "recovery must reject mixed legacy and migrated references: " + failure.getMessage());
        assertTrue(Files.exists(journal), "inconsistent recovery must retain the journal");
        assertTrue(Files.exists(root.resolve(firstTarget)));
        assertTrue(Files.exists(root.resolve(secondTarget)));
        assertEquals(secondLegacy,
                ledger.engine.getTransactionByUuid(ledger.second.getUuid()).getAttachment());
    }

    @Test
    void recoveryRejectsMigratedTargetWhileJournaledFileNotMoved() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-partial-move"), limits());
        final Path root = store.ensureRoot();
        final String firstLegacy = "r\u00e9sum\u00e9.pdf";
        final String secondLegacy = "caf\u00e9.txt";
        final String firstTarget = AttachmentMigration.migratedName(firstLegacy, 128);
        final String secondTarget = AttachmentMigration.migratedName(secondLegacy, 128);
        Files.writeString(root.resolve(firstLegacy), "resume-data");
        Files.writeString(root.resolve(secondLegacy), "cafe-data");
        final LedgerContext ledger = createLedger("partial-move-ledger", firstLegacy, secondLegacy);
        final Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put(firstLegacy, firstTarget);
        mapping.put(secondLegacy, secondTarget);
        final Path journal = AttachmentMigration.journalPath(root);
        AttachmentMigration.writeJournal(journal, mapping);
        Files.move(root.resolve(firstLegacy), root.resolve(firstTarget), StandardCopyOption.ATOMIC_MOVE);
        ledger.engine.updateTransactionAttachments(Map.of(ledger.first.getUuid(), firstTarget));

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(failure.getMessage().contains("mix") || failure.getMessage().contains("inconsistent"),
                "recovery must reject migrated references while another journaled file has not moved: "
                        + failure.getMessage());
        assertTrue(Files.exists(journal), "inconsistent recovery must retain the journal");
        assertTrue(Files.exists(root.resolve(firstTarget)));
        assertTrue(Files.exists(root.resolve(secondLegacy)),
                "unmoved journaled file must stay at its legacy name");
        assertFalse(Files.exists(root.resolve(secondTarget)));
        assertEquals(secondLegacy,
                ledger.engine.getTransactionByUuid(ledger.second.getUuid()).getAttachment());
    }

    @Test
    void recoveryRejectsJournalRowWithoutMatchingMigratedReference() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-missing-row-ref"),
                limits());
        final Path root = store.ensureRoot();
        final String firstLegacy = "r\u00e9sum\u00e9.pdf";
        final String secondLegacy = "caf\u00e9.txt";
        final String firstTarget = AttachmentMigration.migratedName(firstLegacy, 128);
        final String secondTarget = AttachmentMigration.migratedName(secondLegacy, 128);
        Files.writeString(root.resolve(firstTarget), "resume-data");
        Files.writeString(root.resolve(secondTarget), "cafe-data");
        final LedgerContext ledger = createLedger("missing-row-ref-ledger", firstLegacy,
                "valid-attachment.txt");
        final Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put(firstLegacy, firstTarget);
        mapping.put(secondLegacy, secondTarget);
        final Path journal = AttachmentMigration.journalPath(root);
        AttachmentMigration.writeJournal(journal, mapping);
        ledger.engine.updateTransactionAttachments(Map.of(ledger.first.getUuid(), firstTarget));

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(failure.getMessage().contains("no stored migrated reference")
                        || failure.getMessage().contains("inconsistent"),
                "recovery must require a migrated reference for every journal row: "
                        + failure.getMessage());
        assertTrue(Files.exists(journal), "inconsistent recovery must retain the journal");
        assertTrue(Files.exists(root.resolve(firstTarget)));
        assertTrue(Files.exists(root.resolve(secondTarget)));
        assertEquals("valid-attachment.txt",
                ledger.engine.getTransactionByUuid(ledger.second.getUuid()).getAttachment());
    }

    @Test
    void recoveryRejectsJournalRowWithNoStoredLegacyOrMigratedReference() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-zombie-row"),
                limits());
        final Path root = store.ensureRoot();
        final String legacy = "r\u00e9sum\u00e9.pdf";
        final String target = AttachmentMigration.migratedName(legacy, 128);
        Files.writeString(root.resolve(target), "zombie-data");
        final LedgerContext ledger = createLedger("zombie-row-ledger", "valid-attachment.txt",
                "valid-attachment-2.txt");
        final Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put(legacy, target);
        final Path journal = AttachmentMigration.journalPath(root);
        AttachmentMigration.writeJournal(journal, mapping);

        final IOException failure = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, ledger.engine));
        assertTrue(failure.getMessage().contains("no stored legacy or migrated reference")
                        || failure.getMessage().contains("inconsistent"),
                "recovery must reject journal rows with no stored reference: "
                        + failure.getMessage());
        assertTrue(Files.exists(journal), "unrecoverable journal must be retained");
        assertTrue(Files.exists(root.resolve(target)), "moved file must be left untouched");
        assertEquals("valid-attachment.txt",
                ledger.engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
    }

    @Test
    void xstreamPostPublicationSyncFailureKeepsPublishedReferencesInMemory() throws Exception {
        Assumptions.assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"));
        for (final DataStoreType type : new DataStoreType[]{DataStoreType.XML, DataStoreType.BINARY_XSTREAM}) {
            final Path ledgerDir = Files.createDirectories(tempDir.resolve("post-publish-"
                    + type.name().toLowerCase()));
            final Path database = ledgerDir.resolve("post-publish." + type.getDataStore().getFileExt());
            final Engine engine = EngineFactory.bootLocalEngine(database.toString(), EngineFactory.DEFAULT,
                    EngineFactory.EMPTY_PASSWORD, type);
            assertNotNull(engine);
            final LedgerContext ledger = populateLedger(engine, "first.txt", "second.txt");
            final UUID firstUuid = ledger.first.getUuid();
            try {
                // Write+execute without read permits the atomic temp write/replace but makes the
                // parent directory fsync fail after publication.
                Files.setPosixFilePermissions(ledgerDir, PosixFilePermissions.fromString("-wx------"));
                final IOException failure = assertThrows(IOException.class,
                        () -> ledger.engine.updateTransactionAttachments(
                                Map.of(firstUuid, "updated-first.txt")));
                assertTrue(failure.getMessage().contains("published"),
                        "post-publication sync failure must report published state: "
                                + failure.getMessage());
                assertEquals("updated-first.txt", ledger.first.getAttachment(),
                        "published batch must not be reported as rolled back in memory: " + type);
            } finally {
                Files.setPosixFilePermissions(ledgerDir, PosixFilePermissions.fromString("rwx------"));
            }
            EngineFactory.closeEngine(EngineFactory.DEFAULT);
            final Engine reopened = EngineFactory.bootLocalEngine(database.toString(),
                    EngineFactory.DEFAULT, EngineFactory.EMPTY_PASSWORD, type);
            assertEquals("updated-first.txt", reopened.getTransactionByUuid(firstUuid).getAttachment(),
                    "published ledger and memory must agree after post-publication failure: " + type);
            EngineFactory.closeEngine(EngineFactory.DEFAULT);
        }
    }

    @Test
    void hsqldbMigrationConfirmsDatabaseDurabilityBeforeRemovingJournal() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-hsql"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("caf\u00e9.txt"), "hsql-data");
        Files.writeString(root.resolve("valid-attachment.txt"), "valid-data");
        final Path database = tempDir.resolve("hsql-migration" + JpaHsqlDataStore.FILE_EXT);
        final Engine engine = EngineFactory.bootLocalEngine(database.toString(), EngineFactory.DEFAULT,
                EngineFactory.EMPTY_PASSWORD, DataStoreType.HSQL_DATABASE);
        assertNotNull(engine);
        final LedgerContext ledger = populateLedger(engine, "caf\u00e9.txt", "valid-attachment.txt");

        final Map<String, String> mapping = AttachmentMigration.migrate(store, engine);
        final String target = mapping.get("caf\u00e9.txt");
        assertNotNull(target);
        assertEquals(target, engine.getTransactionByUuid(ledger.first.getUuid()).getAttachment());
        assertTrue(Files.exists(root.resolve(target)));
        assertFalse(Files.exists(AttachmentMigration.journalPath(root)));
        engine.confirmAttachmentReferencesDurable();

        EngineFactory.closeEngine(EngineFactory.DEFAULT);
        assertThrows(IOException.class, engine::confirmAttachmentReferencesDurable,
                "a closed or unavailable database must fail the durability barrier closed");
    }

    @Test
    void migrationCollisionAndMissingLegacyFileFailClosedWithoutChanges() throws Exception {
        final AttachmentStore store = new AttachmentStore(tempDir.resolve("migration-collision"), limits());
        final Path root = store.ensureRoot();
        Files.writeString(root.resolve("r\u00e9sum\u00e9.pdf"), "legacy-data");
        final String candidate = AttachmentMigration.migratedName("r\u00e9sum\u00e9.pdf", 128);
        Files.writeString(root.resolve(candidate), "colliding-data");

        final LedgerContext collisionLedger = createLedger("collision-ledger", "r\u00e9sum\u00e9.pdf",
                "valid-attachment.txt");
        final IOException collision = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(store, collisionLedger.engine));
        assertTrue(collision.getMessage().contains("collision"),
                "collision error must be actionable: " + collision.getMessage());
        assertEquals("legacy-data", Files.readString(root.resolve("r\u00e9sum\u00e9.pdf")));
        assertEquals("colliding-data", Files.readString(root.resolve(candidate)));
        assertEquals("r\u00e9sum\u00e9.pdf", collisionLedger.engine.getTransactionByUuid(collisionLedger.first.getUuid()).getAttachment());

        final AttachmentStore missingStore = new AttachmentStore(tempDir.resolve("migration-missing"), limits());
        missingStore.ensureRoot();
        final LedgerContext missingLedger = createLedger("missing-ledger", "missing-legacy\u00e9.pdf",
                "valid-attachment.txt");
        final IOException missing = assertThrows(IOException.class,
                () -> AttachmentMigration.migrate(missingStore, missingLedger.engine));
        assertTrue(missing.getMessage().contains("missing"),
                "missing file error must be actionable: " + missing.getMessage());
        assertEquals("missing-legacy\u00e9.pdf", missingLedger.engine.getTransactionByUuid(missingLedger.first.getUuid()).getAttachment());
    }
}
