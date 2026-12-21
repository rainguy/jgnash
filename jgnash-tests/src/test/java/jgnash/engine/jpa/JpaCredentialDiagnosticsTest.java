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

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Properties;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import jgnash.engine.DataStoreType;
import jgnash.engine.Engine;
import jgnash.engine.EngineFactory;
import jgnash.util.DiagnosticRedactor;
import jgnash.util.LogUtil;

import static jgnash.engine.jpa.JpaConfiguration.JAVAX_PERSISTENCE_JDBC_PASSWORD;
import static jgnash.engine.jpa.JpaConfiguration.JAVAX_PERSISTENCE_JDBC_URL;
import static jgnash.engine.jpa.JpaConfiguration.JAVAX_PERSISTENCE_JDBC_USER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JpaCredentialDiagnosticsTest {

    private static final String PASSWORD = "db-password-canary;with=delimiters";
    private static final String WRONG_PASSWORD = "wrong-db-password-canary";
    private static final String ENGINE_NAME = "credential-diagnostics";

    @TempDir
    Path directory;

    @ParameterizedTest
    @EnumSource(value = DataStoreType.class, names = {"H2_DATABASE", "H2MV_DATABASE", "HSQL_DATABASE"})
    void credentialsAreScopedAndBothJdbcAndJpaCanOpenProtectedFiles(final DataStoreType type) throws SQLException {
        final String file = directory.resolve("credentials" + type.getDataStore().getFileExt()).toString();
        final String originalGlobalPassword = System.getProperty(JAVAX_PERSISTENCE_JDBC_PASSWORD);
        final String originalGlobalUrl = System.getProperty(JAVAX_PERSISTENCE_JDBC_URL);
        final char[] password = PASSWORD.toCharArray();

        final Properties local = JpaConfiguration.getLocalProperties(type, file, password, false);
        final Properties remote = JpaConfiguration.getClientProperties(type, "credentials", "localhost", 1234, password);
        assertNotSame(local, remote);
        assertNotSame(System.getProperties(), local);
        for (final Properties properties : new Properties[]{local, remote}) {
            final String url = properties.getProperty(JAVAX_PERSISTENCE_JDBC_URL);
            assertFalse(url.contains(PASSWORD));
            assertFalse(url.toLowerCase(Locale.ROOT).contains("password="));
            assertEquals(PASSWORD, properties.getProperty(JAVAX_PERSISTENCE_JDBC_PASSWORD));
            assertEquals(JpaConfiguration.DEFAULT_USER, properties.getProperty(JAVAX_PERSISTENCE_JDBC_USER));
        }

        LogUtil.configureLogging();
        final Logger root = Logger.getLogger("");
        final StringBuffer log = new StringBuffer();
        final Handler capture = new Handler() {
            private final SimpleFormatter formatter = new SimpleFormatter();

            @Override
            public void publish(final LogRecord record) {
                log.append(formatter.format(record));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        root.addHandler(capture);
        try {
            final Engine created = EngineFactory.bootLocalEngine(file, ENGINE_NAME, EngineFactory.EMPTY_PASSWORD, type);
            assertNotNull(created);
            EngineFactory.closeEngine(ENGINE_NAME);

            if (type == DataStoreType.HSQL_DATABASE) {
                // Like the legacy fixture generator, seed this database with a fixed test-only SQL literal.
                final Properties unprotected = JpaConfiguration.getLocalProperties(type, file,
                        EngineFactory.EMPTY_PASSWORD, false);
                try (final Connection connection = SqlUtils.openConnection(unprotected);
                     final Statement statement = connection.createStatement()) {
                    statement.execute("SET PASSWORD '" + PASSWORD + "'");
                    statement.execute("SHUTDOWN");
                }
            } else {
                assertTrue(SqlUtils.changePassword(file, EngineFactory.EMPTY_PASSWORD, password));
            }
            assertTrue(SqlUtils.getFileVersion(file, password) > 0);
            assertNull(EngineFactory.bootLocalEngine(file, ENGINE_NAME, WRONG_PASSWORD.toCharArray(), type));
            assertNotNull(EngineFactory.bootLocalEngine(file, ENGINE_NAME, password, type));
        } finally {
            try {
                EngineFactory.closeEngine(ENGINE_NAME);
            } finally {
                root.removeHandler(capture);
            }
        }

        assertTrue(log.toString().contains("Could not open the local database"), "Expected authentication failure in log");
        assertFalse(log.toString().contains("db-password-canary"));
        assertEquals(originalGlobalPassword, System.getProperty(JAVAX_PERSISTENCE_JDBC_PASSWORD));
        assertEquals(originalGlobalUrl, System.getProperty(JAVAX_PERSISTENCE_JDBC_URL));
        assertFalse(System.getProperties().containsValue(PASSWORD));
    }

    @Test
    void diagnosticPropertyDisplayAndExceptionDetailsRedactCredentials() {
        final String uri = "https://demo:uri-canary@localhost/path?access_token=query-canary,tail;segment&mode=read";
        assertEquals("https://[redacted]@localhost/path?access_token=[redacted]&mode=read",
                DiagnosticRedactor.propertyValue("connection.url", uri));
        assertEquals("[redacted]", DiagnosticRedactor.propertyValue("javax.persistence.jdbc.password", PASSWORD));
        assertEquals("Authorization: [redacted]", DiagnosticRedactor.text("Authorization: Bearer header-canary"));
        assertEquals("PASSWORD=[redacted];USER=demo", DiagnosticRedactor.text("PASSWORD='quoted value';USER=demo"));

        final Throwable failure = new IllegalStateException(uri, new SQLException(PASSWORD, "28000", 28));
        failure.addSuppressed(new IllegalArgumentException(WRONG_PASSWORD));
        final Throwable diagnostic = DiagnosticRedactor.exception(failure);
        final StringWriter details = new StringWriter();
        diagnostic.printStackTrace(new PrintWriter(details));

        assertFalse(diagnostic.getLocalizedMessage().contains("canary"));
        assertFalse(details.toString().contains("canary"));
        assertTrue(details.toString().contains("SQLState 28000, error 28"));
        assertTrue(details.toString().contains("java.sql.SQLException"));
    }
}
