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
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Maps in-process JDBC URLs to local database paths so durability barriers can directly sync
 * HSQLDB files whose own writer logs and swallows force errors.
 */
final class JpaDatabasePaths {

    @FunctionalInterface
    interface FileSync {
        void sync(Path file) throws IOException;
    }

    static volatile FileSync fileSync = JpaDatabasePaths::syncFileDurably;

    private static final Map<String, Path> HSQL_BASES = new ConcurrentHashMap<>();

    private static final Set<String> HSQL_SUFFIXES = Set.of(".script", ".log", ".data", ".backup",
            ".properties", ".lobs", ".tmp");

    private JpaDatabasePaths() {
    }

    static void registerHsql(final String jdbcUrl, final String basePath) {
        if (jdbcUrl == null || basePath == null) {
            return;
        }
        HSQL_BASES.put(normalizeUrl(jdbcUrl), Paths.get(basePath).toAbsolutePath().normalize());
    }

    private static String normalizeUrl(final String jdbcUrl) {
        final int semicolon = jdbcUrl.indexOf(';');
        final String trimmed = semicolon >= 0 ? jdbcUrl.substring(0, semicolon) : jdbcUrl;
        return trimmed.trim();
    }

    private static Path resolveHsqlBase(final String jdbcUrl) {
        if (jdbcUrl == null) {
            return null;
        }
        final String normalized = normalizeUrl(jdbcUrl);
        final Path registered = HSQL_BASES.get(normalized);
        if (registered != null) {
            return registered;
        }
        final String filePrefix = "jdbc:hsqldb:file:";
        if (normalized.startsWith(filePrefix) && normalized.length() > filePrefix.length()) {
            return Paths.get(normalized.substring(filePrefix.length())).toAbsolutePath().normalize();
        }
        return null;
    }

    static void syncFileDurably(final Path file) throws IOException {
        try (final FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    static void syncHsqlDatabaseFiles(final String jdbcUrl) throws IOException {
        final Path base = resolveHsqlBase(jdbcUrl);
        if (base == null) {
            throw new IOException("Unable to locate HSQLDB database files for durability barrier");
        }
        final Path parent = base.getParent();
        final Path baseName = base.getFileName();
        if (parent == null || baseName == null) {
            throw new IOException("HSQLDB database path has no parent directory");
        }
        final List<Path> files = new ArrayList<>();
        boolean mainFile = false;
        try (final DirectoryStream<Path> stream = Files.newDirectoryStream(parent)) {
            for (final Path path : stream) {
                final String name = path.getFileName().toString();
                if (!name.startsWith(baseName.toString() + ".")) {
                    continue;
                }
                if (name.endsWith(".lck")) {
                    continue;
                }
                final int dot = name.lastIndexOf('.');
                final String suffix = dot < 0 ? "" : name.substring(dot);
                if (Files.isSymbolicLink(path)) {
                    throw new IOException("HSQLDB database file is a symbolic link: " + name);
                }
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (dot < 0 || !HSQL_SUFFIXES.contains(suffix)) {
                    throw new IOException("Unexpected HSQLDB database file during durability barrier: "
                            + name);
                }
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    files.add(path);
                    if (name.endsWith(".script") || name.endsWith(".log") || name.endsWith(".data")) {
                        mainFile = true;
                    }
                }
            }
        }
        if (files.isEmpty() || !mainFile) {
            throw new IOException("No HSQLDB database files found for durability barrier at " + base);
        }
        for (final Path file : files) {
            try {
                fileSync.sync(file);
            } catch (final IOException | UnsupportedOperationException e) {
                throw new IOException("Unable to sync HSQLDB database file " + file.getFileName(), e);
            }
        }
        try (final FileChannel directory = FileChannel.open(parent, StandardOpenOption.READ)) {
            directory.force(true);
        } catch (final IOException | UnsupportedOperationException e) {
            throw new IOException("Unable to sync HSQLDB database directory", e);
        }
    }
}
