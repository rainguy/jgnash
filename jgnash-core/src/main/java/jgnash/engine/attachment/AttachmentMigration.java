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
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package jgnash.engine.attachment;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import jgnash.engine.Engine;
import jgnash.engine.Transaction;

/**
 * Migrates legacy attachment file names into the portable ASCII namespace enforced by the
 * secure remote attachment channel. Both on-disk files and stored transaction references are
 * remapped together using a durable journal in the private staging directory, so an interrupted
 * or crashed migration is resumed safely on the next start. Preflight collisions and missing
 * files fail closed without changing files or references.
 */
public final class AttachmentMigration {

    private static final String MISSING_SOURCE = "Legacy attachment file is missing for stored reference ";
    private static final String JOURNAL_HEADER = "JGNASH-ATTACHMENT-MIGRATION/1";
    private static final String JOURNAL_FILE_NAME = ".jgnash-migration-journal";
    private static final Set<String> RESERVED = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    private AttachmentMigration() {
    }

    /**
     * Remaps legacy attachment names for an upgraded ledger. The caller must not serve remote
     * clients until this completes. A journal is persisted before any file is moved; collisions,
     * missing files, or non-regular files are rejected during preflight before any change, while
     * a failure after the journal is written leaves the journal in place so the next start can
     * resume to a consistent state.
     *
     * @return mapping of legacy names to new portable names
     */
    public static Map<String, String> migrate(final AttachmentStore store, final Engine engine)
            throws IOException {
        if (store == null || engine == null) {
            throw new IOException("Attachment migration requires a store and engine");
        }
        return migrate(store, engine, engine::confirmAttachmentReferencesDurable);
    }

    @FunctionalInterface
    interface DurabilityBarrier {
        void confirm() throws IOException;
    }

    static Map<String, String> migrate(final AttachmentStore store, final Engine engine,
                                       final DurabilityBarrier durabilityBarrier) throws IOException {
        if (store == null || engine == null || durabilityBarrier == null) {
            throw new IOException("Attachment migration requires a store, engine, and durability barrier");
        }
        final Path root = store.ensureRoot();
        final int maxBytes = store.maxAttachmentPathBytes();
        final Path journal = journalPath(root);
        final boolean journalExists = Files.exists(journal, LinkOption.NOFOLLOW_LINKS);
        final Map<String, String> journalMapping = journalExists ? readJournal(journal, maxBytes) : Map.of();
        checkInterrupted();

        final List<Transaction> transactions = engine.getTransactionsWithAttachmentsChecked();
        final Map<String, List<String>> referencesByIdentity = referencesByIdentity(root, transactions);
        final Map<String, List<String>> rootNamesByIdentity = rootNamesByIdentity(root);
        final Map<String, String> mapping = new LinkedHashMap<>(journalMapping);
        for (final Transaction transaction : transactions) {
            final String legacy = transaction.getAttachment();
            if (legacy == null || legacy.isEmpty() || isValid(legacy, maxBytes)) {
                continue;
            }
            final String candidate = migratedName(legacy, maxBytes);
            final String existing = mapping.get(legacy);
            if (existing != null && !existing.equals(candidate)) {
                throw new IOException("Attachment migration journal target mismatch for '" + legacy
                        + "' -> '" + existing + "' (expected '" + candidate + "'); remove the stale "
                        + "migration journal only after verifying the attachment files");
            }
            mapping.putIfAbsent(legacy, candidate);
        }
        if (mapping.isEmpty()) {
            if (journalExists) {
                deleteJournalDurably(journal);
            }
            return Map.of();
        }

        final List<String> moves = preflight(root, maxBytes, mapping, journalMapping, journalExists,
                rootNamesByIdentity, referencesByIdentity);
        try {
            // Persist the staging directory entry before the journal and any file rename.
            forceDirectory(root);
            if (!mapping.equals(journalMapping) || !journalExists) {
                writeJournal(journal, mapping);
            } else {
                forceDirectory(journal.getParent());
            }
            for (final String legacy : moves) {
                checkInterrupted();
                final Path source = resolve(root, legacy);
                final Path target = resolve(root, mapping.get(legacy));
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Attachment migration name collision for '" + legacy
                            + "' -> '" + mapping.get(legacy) + "'");
                }
                try {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (final AtomicMoveNotSupportedException e) {
                    throw new IOException("Atomic attachment migration move is not supported for '"
                            + legacy + "'", e);
                }
            }
            verifyTargets(root, mapping);
            // Persist attachment directory entries (renames) before committing references.
            forceDirectory(root);
            checkInterrupted();

            final Map<UUID, String> updates = new LinkedHashMap<>();
            for (final Transaction transaction : transactions) {
                final String legacy = transaction.getAttachment();
                if (legacy == null) {
                    continue;
                }
                final String target = mapping.get(legacy);
                if (target != null && !target.equals(legacy)) {
                    updates.put(transaction.getUuid(), target);
                }
            }
            if (!updates.isEmpty()) {
                engine.updateTransactionAttachments(updates);
            }
            // Confirm the committed reference batch has reached durable storage before the
            // recovery journal is removed; H2 and HSQLDB may defer log syncing after commit.
            durabilityBarrier.confirm();
            checkInterrupted();
            verifyReferences(engine, mapping);
            deleteJournalDurably(journal);
        } catch (final IOException | RuntimeException e) {
            final boolean retained = Files.exists(journal, LinkOption.NOFOLLOW_LINKS);
            final String suffix = retained
                    ? " (migration journal retained for recovery at " + journal + ')'
                    : " (migration journal is not present at " + journal
                            + "; directory durability could not be confirmed)";
            if (e instanceof IOException io) {
                throw new IOException(io.getMessage() + suffix, io);
            }
            throw new IOException("Attachment migration failed" + suffix, e);
        }
        return Map.copyOf(mapping);
    }

    /**
     * Computes the deterministic portable ASCII replacement name for a legacy attachment name.
     */
    public static String migratedName(final String legacyName, final int maxBytes) throws IOException {
        if (legacyName == null || legacyName.isEmpty()) {
            throw new IOException("Legacy attachment name is empty");
        }
        final String digest = sha256Hex(legacyName).substring(0, 12);
        String sanitized = legacyName.replaceAll("[^A-Za-z0-9._ -]", "_");
        sanitized = sanitized.replaceAll("^[ .]+", "").replaceAll("[ .]+$", "");
        if (sanitized.isEmpty()) {
            sanitized = "attachment";
        }
        String base = sanitized;
        String extension = "";
        final int dot = sanitized.lastIndexOf('.');
        if (dot > 0 && dot < sanitized.length() - 1) {
            final String candidateExtension = sanitized.substring(dot + 1);
            if (candidateExtension.length() <= 16 && candidateExtension.matches("[A-Za-z0-9]+")) {
                base = sanitized.substring(0, dot);
                extension = "." + candidateExtension;
            }
        }
        base = base.replaceAll("[ .]+$", "");
        if (base.isEmpty()) {
            base = "attachment";
        }
        if (RESERVED.contains(base.toUpperCase(Locale.ROOT))) {
            base = "attachment-" + base;
        }
        final String suffix = "-" + digest + extension;
        final int limit = Math.min(255, maxBytes);
        if (limit <= suffix.length() + 1) {
            throw new IOException("Attachment name limit is too small to migrate legacy names");
        }
        if (base.length() + suffix.length() > limit) {
            base = base.substring(0, limit - suffix.length());
            base = base.replaceAll("[ .]+$", "");
            if (base.isEmpty()) {
                base = "a";
            }
        }
        final String candidate = base + suffix;
        AttachmentStore.validateFileName(candidate, maxBytes);
        return candidate;
    }

    static Path journalPath(final Path root) {
        return root.resolve(AttachmentStore.STAGING_DIRECTORY_NAME).resolve(JOURNAL_FILE_NAME);
    }

    static void writeJournal(final Path journal, final Map<String, String> mapping) throws IOException {
        if (journal == null || mapping == null || mapping.isEmpty()) {
            throw new IOException("Attachment migration journal requires mappings");
        }
        final Path parent = journal.getParent();
        if (parent == null || Files.isSymbolicLink(parent)
                || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Attachment migration journal directory is not a real directory");
        }
        if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) {
            final BasicFileAttributes existing = Files.readAttributes(journal, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (existing.isSymbolicLink() || !existing.isRegularFile()) {
                throw new IOException("Attachment migration journal is not a regular file");
            }
        }
        final StringBuilder builder = new StringBuilder(JOURNAL_HEADER).append('\n');
        final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        for (final Map.Entry<String, String> entry : mapping.entrySet()) {
            builder.append(encoder.encodeToString(entry.getKey().getBytes(StandardCharsets.UTF_8)))
                    .append(' ')
                    .append(encoder.encodeToString(entry.getValue().getBytes(StandardCharsets.UTF_8)))
                    .append('\n');
        }
        final Path temp = parent.resolve(JOURNAL_FILE_NAME + ".tmp-" + UUID.randomUUID());
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                final ByteBuffer buffer = ByteBuffer.wrap(builder.toString().getBytes(StandardCharsets.UTF_8));
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temp, journal, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (final AtomicMoveNotSupportedException e) {
                throw new IOException("Atomic attachment migration journal update is not supported", e);
            }
            // The forced file data is only durable once the renamed directory entry is forced.
            forceDirectory(parent);
        } catch (final IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (final IOException ignored) {
                // best effort cleanup of the uncommitted journal
            }
            throw e instanceof IOException io ? io : new IOException("Unable to write migration journal", e);
        }
    }

    private static Map<String, String> readJournal(final Path journal, final int maxBytes) throws IOException {
        final BasicFileAttributes attributes = Files.readAttributes(journal, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
            throw new IOException("Attachment migration journal is not a regular file");
        }
        final List<String> lines = Files.readAllLines(journal, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !JOURNAL_HEADER.equals(lines.get(0))) {
            throw new IOException("Invalid attachment migration journal header");
        }
        final Base64.Decoder decoder = Base64.getUrlDecoder();
        final Map<String, String> mapping = new LinkedHashMap<>();
        for (int i = 1; i < lines.size(); i++) {
            final String line = lines.get(i);
            if (line.isEmpty()) {
                continue;
            }
            final String[] fields = line.split(" ", -1);
            if (fields.length != 2 || fields[0].isEmpty() || fields[1].isEmpty()) {
                throw new IOException("Malformed attachment migration journal entry");
            }
            final String legacy;
            final String target;
            try {
                legacy = new String(decoder.decode(fields[0]), StandardCharsets.UTF_8);
                target = new String(decoder.decode(fields[1]), StandardCharsets.UTF_8);
            } catch (final IllegalArgumentException e) {
                throw new IOException("Malformed attachment migration journal encoding", e);
            }
            validateMappingEntry(legacy, target, maxBytes);
            if (mapping.put(legacy, target) != null) {
                throw new IOException("Duplicate attachment migration journal entry for '" + legacy + "'");
            }
        }
        return mapping;
    }

    private static List<String> preflight(final Path root, final int maxBytes,
                                          final Map<String, String> mapping,
                                          final Map<String, String> journalMapping,
                                          final boolean journalExists,
                                          final Map<String, List<String>> rootNamesByIdentity,
                                          final Map<String, List<String>> referencesByIdentity)
            throws IOException {
        final Set<String> targetIdentities = new HashSet<>();
        final Set<String> sourceIdentities = new HashSet<>();
        final List<String> moves = new ArrayList<>();
        boolean migratedTargetReferenceSeen = false;
        boolean legacyReferenceSeen = false;
        boolean unmovedJournalEntrySeen = false;
        boolean unjournaledTargetEntrySeen = false;
        final List<String> missingTargetReferences = new ArrayList<>();
        final List<String> missingLegacyReferences = new ArrayList<>();
        for (final Map.Entry<String, String> entry : mapping.entrySet()) {
            final String legacy = entry.getKey();
            final String target = entry.getValue();
            validateMappingEntry(legacy, target, maxBytes);
            final Path source = resolve(root, legacy);
            final Path targetPath = resolve(root, target);
            final String targetIdentity = fileIdentity(targetPath.getFileName().toString());
            final String sourceIdentity = fileIdentity(source.getFileName().toString());
            if (!targetIdentities.add(targetIdentity)) {
                throw new IOException("Attachment migration name collision for multiple legacy references "
                        + "mapping to '" + target + "'");
            }
            if (!sourceIdentities.add(sourceIdentity)) {
                throw new IOException("Attachment migration name collision for case-equivalent legacy "
                        + "references including '" + legacy + "'");
            }
            final boolean sourceExists = Files.exists(source, LinkOption.NOFOLLOW_LINKS);
            final boolean targetExists = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS);
            final boolean resumedTarget = journalExists && journalMapping.containsKey(legacy);
            final List<String> sourceReferences = referencesByIdentity.get(sourceIdentity);
            if (sourceReferences != null) {
                for (final String reference : sourceReferences) {
                    if (!reference.equals(legacy)) {
                        throw new IOException("Attachment migration name collision for '" + legacy
                                + "' -> '" + target + "'; stored attachment reference '" + reference
                                + "' resolves to the same source file");
                    }
                    legacyReferenceSeen = true;
                }
            } else {
                missingLegacyReferences.add("'" + legacy + "' -> '" + target + "'");
            }
            final List<String> targetReferences = referencesByIdentity.get(targetIdentity);
            boolean exactTargetReferenced = false;
            if (targetReferences != null) {
                for (final String reference : targetReferences) {
                    if (!reference.equals(target)) {
                        throw new IOException("Attachment migration name collision for '" + legacy
                                + "' -> '" + target + "'; stored attachment reference '" + reference
                                + "' resolves to the migration target");
                    }
                    exactTargetReferenced = true;
                    migratedTargetReferenceSeen = true;
                    if (!(resumedTarget && targetExists && !sourceExists)) {
                        throw new IOException("Attachment migration name collision for '" + legacy
                                + "' -> '" + target + "'; a transaction already references the migration "
                                + "target and the journaled move is not in a consistent recovery state");
                    }
                    if (!journalMapping.containsKey(legacy)) {
                        unjournaledTargetEntrySeen = true;
                    }
                }
            }
            if (!exactTargetReferenced) {
                missingTargetReferences.add("'" + legacy + "' -> '" + target + "'");
            }
            if (sourceExists || !targetExists) {
                unmovedJournalEntrySeen = true;
            }
            if (sourceExists) {
                requireRegular(source, "Legacy attachment '" + legacy + "'");
            }
            if (targetExists) {
                requireRegular(targetPath, "Attachment migration target '" + target + "'");
            }
            if (sourceExists && targetExists) {
                throw new IOException("Attachment migration name collision for '" + legacy + "' -> '"
                        + target + "'; both the legacy and target files exist");
            }
            if (targetExists && !resumedTarget) {
                throw new IOException("Attachment migration name collision for '" + legacy + "' -> '"
                        + target + "'; rename the colliding file or reference before starting the "
                        + "secure server");
            }
            if (!sourceExists && !targetExists) {
                throw new IOException(MISSING_SOURCE + "'" + legacy + "'; restore or rename the "
                        + "attachment file in " + root + " before starting the secure server");
            }
            final List<String> sameIdentity = rootNamesByIdentity.get(targetIdentity);
            if (sameIdentity != null) {
                for (final String existingName : sameIdentity) {
                    if (!existingName.equals(target)) {
                        throw new IOException("Attachment migration name collision for '" + legacy
                                + "' -> '" + target + "'; existing file '" + existingName
                                + "' differs only by case or normalization");
                    }
                }
            }
            if (targetExists && sameIdentity == null) {
                throw new IOException("Attachment migration name collision for '" + legacy + "' -> '"
                        + target + "'; target is not a direct root entry");
            }
            if (sourceExists) {
                moves.add(legacy);
            }
        }
        if (journalExists && !migratedTargetReferenceSeen && !missingLegacyReferences.isEmpty()) {
            // A pre-commit recovery resumes from the journal while the ledger still references
            // the legacy names. A journal row with neither a legacy nor a migrated stored
            // reference is an unrecoverable state and must not be silently discarded.
            throw new IOException("Attachment migration recovery is inconsistent; journaled mappings "
                    + "have no stored legacy or migrated reference: "
                    + String.join(", ", missingLegacyReferences)
                    + "; restore the journal or references before starting the secure server");
        }
        if (migratedTargetReferenceSeen) {
            // The migration moves every journaled file before applying one atomic reference batch.
            // Accepting already-migrated references is only valid when the journal and references
            // as a whole reflect that completed move, never a mixed old/new state.
            if (!journalExists || unjournaledTargetEntrySeen) {
                throw new IOException("Attachment migration recovery is inconsistent; stored references "
                        + "use migration targets without a matching journaled move; restore the journal "
                        + "or references before starting the secure server");
            }
            if (legacyReferenceSeen) {
                throw new IOException("Attachment migration recovery is inconsistent; stored references "
                        + "mix migrated and legacy attachment names; restore a consistent ledger before "
                        + "starting the secure server");
            }
            if (unmovedJournalEntrySeen) {
                throw new IOException("Attachment migration recovery is inconsistent; stored references "
                        + "use migration targets while a journaled attachment file has not moved; restore "
                        + "the attachment files before starting the secure server");
            }
            if (!missingTargetReferences.isEmpty()) {
                throw new IOException("Attachment migration recovery is inconsistent; journaled mappings "
                        + "have no stored migrated reference: "
                        + String.join(", ", missingTargetReferences)
                        + "; restore the journal or references before starting the secure server");
            }
        }
        return moves;
    }

    private static void verifyTargets(final Path root, final Map<String, String> mapping) throws IOException {
        for (final Map.Entry<String, String> entry : mapping.entrySet()) {
            final Path source = resolve(root, entry.getKey());
            final Path target = resolve(root, entry.getValue());
            if (Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Legacy attachment file still exists after migration: '"
                        + entry.getKey() + "'");
            }
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Migrated attachment file is missing: '" + entry.getValue() + "'");
            }
            requireRegular(target, "Migrated attachment '" + entry.getValue() + "'");
        }
    }

    private static void verifyReferences(final Engine engine, final Map<String, String> mapping)
            throws IOException {
        final List<Transaction> transactions = engine.getTransactionsWithAttachmentsChecked();
        for (final Transaction transaction : transactions) {
            final String attachment = transaction.getAttachment();
            if (attachment != null && mapping.containsKey(attachment)) {
                throw new IOException("Attachment reference migration did not commit for transaction "
                        + transaction.getUuid() + " ('" + attachment + "')");
            }
        }
    }

    private static void requireRegular(final Path path, final String description) throws IOException {
        final BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
            throw new IOException(description + " is not a regular file; replace it before starting the "
                    + "secure server");
        }
    }

    private static Map<String, List<String>> rootNamesByIdentity(final Path root) throws IOException {
        final Map<String, List<String>> identities = new HashMap<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (final Path path : stream) {
                final String name = path.getFileName().toString();
                if (AttachmentStore.STAGING_DIRECTORY_NAME.equals(name)) {
                    continue;
                }
                identities.computeIfAbsent(fileIdentity(name), ignored -> new ArrayList<>())
                        .add(name);
            }
        }
        return identities;
    }

    private static Map<String, List<String>> referencesByIdentity(final Path root,
                                                                  final List<Transaction> transactions)
            throws IOException {
        final Map<String, List<String>> identities = new HashMap<>();
        for (final Transaction transaction : transactions) {
            final String attachment = transaction.getAttachment();
            if (attachment == null || attachment.isEmpty()) {
                continue;
            }
            final Path resolved = resolve(root, attachment);
            final String identity = fileIdentity(resolved.getFileName().toString());
            identities.computeIfAbsent(identity, ignored -> new ArrayList<>()).add(attachment);
        }
        return identities;
    }

    private static String fileIdentity(final String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static void validateMappingEntry(final String legacy, final String target, final int maxBytes)
            throws IOException {
        if (legacy == null || legacy.isEmpty()) {
            throw new IOException("Legacy attachment name is empty");
        }
        AttachmentStore.validateFileName(target, maxBytes);
        if (legacy.equals(target)) {
            throw new IOException("Attachment migration mapping does not change '" + legacy + "'");
        }
        if (isValid(legacy, maxBytes)) {
            throw new IOException("Attachment migration journal source '" + legacy
                    + "' is already portable and must not be rewritten");
        }
        final String expected = migratedName(legacy, maxBytes);
        if (!expected.equals(target)) {
            throw new IOException("Attachment migration journal target mismatch for '" + legacy
                    + "' -> '" + target + "' (expected '" + expected + "')");
        }
    }

    private static void deleteJournalDurably(final Path journal) throws IOException {
        Files.deleteIfExists(journal);
        final Path parent = journal.getParent();
        if (parent == null) {
            throw new IOException("Attachment migration journal has no parent directory");
        }
        forceDirectory(parent);
    }

    private static void forceDirectory(final Path directory) throws IOException {
        if (directory == null) {
            throw new IOException("Attachment migration directory durability sync requires a directory");
        }
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (final IOException | UnsupportedOperationException e) {
            throw new IOException("Attachment migration requires durable directory sync at '" + directory
                    + "'; refusing crash-unsafe migration", e);
        }
    }

    private static void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("Attachment migration was interrupted; the migration journal is retained "
                    + "for recovery on the next start");
        }
    }

    private static boolean isValid(final String name, final int maxBytes) {
        try {
            AttachmentStore.validateFileName(name, maxBytes);
            return true;
        } catch (final IOException e) {
            return false;
        }
    }

    private static Path resolve(final Path root, final String name) throws IOException {
        final Path target = root.resolve(name).normalize();
        if (!target.startsWith(root) || !target.getParent().equals(root)) {
            throw new IOException("Attachment migration path escapes the attachment root");
        }
        return target;
    }

    private static String sha256Hex(final String value) {
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder(digest.length * 2);
            for (final byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16));
                hex.append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
