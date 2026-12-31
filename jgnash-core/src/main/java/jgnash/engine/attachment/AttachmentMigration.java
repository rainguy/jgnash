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
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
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
 * remapped together, with collision detection and rollback on partial failure.
 */
public final class AttachmentMigration {

    private static final String MISSING_SOURCE = "Legacy attachment file is missing for stored reference ";
    private static final Set<String> RESERVED = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    private AttachmentMigration() {
    }

    /**
     * Remaps legacy attachment names for an upgraded ledger. The caller must not serve remote
     * clients until this completes. Any collision, missing file, or partial failure aborts the
     * migration with an actionable error and leaves files and references unchanged.
     *
     * @return mapping of legacy names to new portable names
     */
    public static Map<String, String> migrate(final AttachmentStore store, final Engine engine)
            throws IOException {
        final Path root = store.ensureRoot();
        final int maxBytes = store.maxAttachmentPathBytes();
        final List<Transaction> transactions = engine.getTransactionsWithAttachments();

        final Map<String, String> mapping = new LinkedHashMap<>();
        final Map<String, Path> sources = new LinkedHashMap<>();
        final Set<String> existingIdentities = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (final Path path : stream) {
                final String name = path.getFileName().toString();
                if (AttachmentStore.STAGING_DIRECTORY_NAME.equals(name)) {
                    continue;
                }
                existingIdentities.add(name.toLowerCase(Locale.ROOT));
            }
        }

        for (final Transaction transaction : transactions) {
            final String legacy = transaction.getAttachment();
            if (legacy == null || legacy.isEmpty() || isValid(legacy, maxBytes)) {
                continue;
            }
            final String target = mapping.get(legacy);
            if (target == null) {
                final String candidate = migratedName(legacy, maxBytes);
                final String identity = candidate.toLowerCase(Locale.ROOT);
                if (existingIdentities.contains(identity) || mapping.containsValue(candidate)) {
                    throw new IOException("Attachment migration name collision for '" + legacy
                            + "' -> '" + candidate + "'; rename the colliding file or reference before "
                            + "starting the secure server");
                }
                final Path source = resolve(root, legacy);
                if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException(MISSING_SOURCE + "'" + legacy + "'; restore or rename the "
                            + "attachment file in " + root + " before starting the secure server");
                }
                final BasicFileAttributes attributes = Files.readAttributes(source,
                        BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
                    throw new IOException("Legacy attachment '" + legacy + "' is not a regular file; "
                            + "replace it before starting the secure server");
                }
                mapping.put(legacy, candidate);
                sources.put(legacy, source);
                existingIdentities.add(identity);
            }
        }
        if (mapping.isEmpty()) {
            return Map.of();
        }

        final List<String> moved = new ArrayList<>();
        final Map<UUID, String> updated = new LinkedHashMap<>();
        try {
            for (final Map.Entry<String, String> entry : mapping.entrySet()) {
                final Path source = sources.get(entry.getKey());
                final Path target = resolve(root, entry.getValue());
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Attachment migration name collision for '" + entry.getKey()
                            + "' -> '" + entry.getValue() + "'; rename the colliding file or reference "
                            + "before starting the secure server");
                }
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                moved.add(entry.getKey());
            }
            for (final Transaction transaction : transactions) {
                final String legacy = transaction.getAttachment();
                if (legacy == null) {
                    continue;
                }
                final String target = mapping.get(legacy);
                if (target == null) {
                    continue;
                }
                if (!engine.updateTransactionAttachment(transaction.getUuid(), target)) {
                    throw new IOException("Unable to update stored attachment reference '" + legacy
                            + "' for transaction " + transaction.getUuid());
                }
                updated.put(transaction.getUuid(), legacy);
            }
        } catch (final IOException | RuntimeException e) {
            for (final Map.Entry<UUID, String> entry : updated.entrySet()) {
                engine.updateTransactionAttachment(entry.getKey(), entry.getValue());
            }
            for (int i = moved.size() - 1; i >= 0; i--) {
                final String legacy = moved.get(i);
                try {
                    Files.move(resolve(root, mapping.get(legacy)), sources.get(legacy));
                } catch (final IOException ignored) {
                    // best effort rollback
                }
            }
            throw e instanceof IOException io ? io : new IOException("Attachment migration failed", e);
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
