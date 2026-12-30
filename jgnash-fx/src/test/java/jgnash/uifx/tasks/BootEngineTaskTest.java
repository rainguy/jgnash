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
package jgnash.uifx.tasks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.prefs.Preferences;

import jgnash.engine.EngineException;
import jgnash.engine.EngineFactory;
import jgnash.engine.remote.RemoteSecurityContext;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BootEngineTaskTest {

    private static final String[] PREFERENCE_KEYS = {
            "LastRemote", "LastUsedPassword", "LastDatabase", "LastHost", "LastPort"
    };

    @Test
    void rememberedPasswordlessRemoteWithoutConfigDoesNotFallBackToLocalLedger(@TempDir final Path tempDir)
            throws Exception {
        final Preferences preferences = Preferences.userNodeForPackage(EngineFactory.class);
        final String[] previousValues = new String[PREFERENCE_KEYS.length];
        for (int i = 0; i < PREFERENCE_KEYS.length; i++) {
            previousValues[i] = preferences.get(PREFERENCE_KEYS[i], null);
        }
        final String previousProperty = System.getProperty("jgnash.remote.clientConfig");
        final Path localLedger = tempDir.resolve("existing-local.h2.db");
        Files.writeString(localLedger, "existing-local-ledger");

        try {
            preferences.putBoolean("LastRemote", true);
            preferences.putBoolean("LastUsedPassword", false);
            preferences.put("LastDatabase", localLedger.toString());
            preferences.put("LastHost", "remote.example");
            preferences.putInt("LastPort", 45123);
            System.setProperty("jgnash.remote.clientConfig",
                    tempDir.resolve("missing-client.properties").toString());
            RemoteSecurityContext.clearApplicationClientConfig();

            final BootEngineTask.BootTarget target = BootEngineTask.rememberedBootTarget();
            assertTrue(target.remote(), "remembered passwordless remote session must not use the local branch");
            assertNull(target.localFile());
            assertEquals("remote.example", target.serverName());
            assertEquals(45123, target.port());

            final EngineException failure = assertThrows(EngineException.class,
                    () -> EngineFactory.bootClientEngine("remote.example", 45123,
                            EngineFactory.EMPTY_PASSWORD, EngineFactory.DEFAULT));
            assertTrue(failure.getMessage() != null
                            && failure.getMessage().contains("Remote security configuration"),
                    "missing remote configuration must fail with an actionable error: " + failure.getMessage());

            assertTrue(EngineFactory.getLastRemote(), "last database preferences must remain remote");
            assertFalse(EngineFactory.usedPassword());
            assertEquals("remote.example", EngineFactory.getLastHost());
            assertEquals(45123, EngineFactory.getLastPort());
            assertEquals(localLedger.toString(), EngineFactory.getLastDatabase(),
                    "last database must not be replaced with the local ledger");
            assertEquals("existing-local-ledger", Files.readString(localLedger),
                    "existing local ledger must not be opened as a fallback");
        } finally {
            for (int i = 0; i < PREFERENCE_KEYS.length; i++) {
                if (previousValues[i] == null) {
                    preferences.remove(PREFERENCE_KEYS[i]);
                } else {
                    preferences.put(PREFERENCE_KEYS[i], previousValues[i]);
                }
            }
            if (previousProperty == null) {
                System.clearProperty("jgnash.remote.clientConfig");
            } else {
                System.setProperty("jgnash.remote.clientConfig", previousProperty);
            }
            RemoteSecurityContext.clearApplicationClientConfig();
        }
    }
}
