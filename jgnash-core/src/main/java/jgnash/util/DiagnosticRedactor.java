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
package jgnash.util;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.persistence.PersistenceException;

/**
 * Removes credentials from diagnostic text and exceptions sent to logs or the UI.
 */
public final class DiagnosticRedactor {

    private static final String REDACTED = "[redacted]";
    private static final String SECRET_KEY = "[\\w.-]*(?:password|passwd|pwd|passphrase|token|api[._-]?key"
            + "|secret(?:[._-]?(?:access[._-]?)?key)?|credentials?|authorization)";
    private static final Pattern SECRET_PROPERTY = Pattern.compile(SECRET_KEY, Pattern.CASE_INSENSITIVE);
    private static final Pattern USER_INFO = Pattern.compile("(://)[^/\\s?#@]+@");
    private static final Pattern SECRET_QUERY = Pattern.compile("(?i)([?&]" + SECRET_KEY + "=)[^&#\\s]+");
    private static final Pattern SECRET_VALUE = Pattern.compile(
            "(?i)(?<![\\w.-])(" + SECRET_KEY + "[\"']?\\s*[:=]\\s*)"
                    + "(?:Bearer\\s+[^\\s,;]+|Basic\\s+[^\\s,;]+|\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'"
                    + "|[^\\s&;,#]+)");

    private DiagnosticRedactor() {
    }

    public static String text(final String value) {
        if (value == null) {
            return null;
        }

        final String withoutUserInfo = USER_INFO.matcher(value).replaceAll("$1" + REDACTED + "@");
        final String withoutQuerySecrets = SECRET_QUERY.matcher(withoutUserInfo).replaceAll("$1" + REDACTED);
        return SECRET_VALUE.matcher(withoutQuerySecrets).replaceAll("$1" + REDACTED);
    }

    public static String propertyValue(final String key, final String value) {
        return SECRET_PROPERTY.matcher(key).matches() ? REDACTED : text(value);
    }

    public static Throwable exception(final Throwable throwable) {
        return copy(throwable, hasDatabaseFailure(throwable), new IdentityHashMap<>());
    }

    public static Throwable databaseFailure(final Throwable throwable) {
        return copy(throwable, true, new IdentityHashMap<>());
    }

    private static boolean hasDatabaseFailure(final Throwable throwable) {
        final Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        final List<Throwable> pending = new ArrayList<>();
        pending.add(throwable);

        for (int i = 0; i < pending.size(); i++) {
            final Throwable current = pending.get(i);
            if (visited.add(current)) {
                if (current instanceof SQLException || current instanceof PersistenceException) {
                    return true;
                }
                if (current.getCause() != null) {
                    pending.add(current.getCause());
                }
                Collections.addAll(pending, current.getSuppressed());
            }
        }

        return false;
    }

    private static Throwable copy(final Throwable original, final boolean database,
                                  final Map<Throwable, Throwable> copies) {
        final Throwable existing = copies.get(original);
        if (existing != null) {
            return existing;
        }

        // Drivers may include raw connection details or bound SQL values with no credential label.
        final String message = database ? databaseMessage(original) : text(original.getLocalizedMessage());
        final Throwable safe = new DiagnosticException(original.getClass().getName(), message);
        copies.put(original, safe);
        safe.setStackTrace(original.getStackTrace());

        if (original.getCause() != null && original.getCause() != original) {
            safe.initCause(copy(original.getCause(), database, copies));
        }
        for (final Throwable suppressed : original.getSuppressed()) {
            safe.addSuppressed(copy(suppressed, database, copies));
        }

        return safe;
    }

    private static String databaseMessage(final Throwable throwable) {
        if (throwable instanceof SQLException sqlException) {
            final String state = sqlException.getSQLState();
            if (state != null && state.matches("[A-Z0-9]{5}")) {
                return "Database operation failed (SQLState " + state + ", error " + sqlException.getErrorCode() + ")";
            }
        }
        return "Database operation failed";
    }

    private static final class DiagnosticException extends RuntimeException {

        private final String originalType;

        private DiagnosticException(final String originalType, final String message) {
            super(message);
            this.originalType = originalType;
        }

        @Override
        public String toString() {
            return getMessage() == null ? originalType : originalType + ": " + getMessage();
        }
    }
}
