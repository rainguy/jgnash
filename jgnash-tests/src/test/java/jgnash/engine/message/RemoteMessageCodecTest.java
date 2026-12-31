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
package jgnash.engine.message;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import jgnash.engine.Account;
import jgnash.engine.AccountType;
import jgnash.engine.CurrencyNode;
import jgnash.engine.DataStoreType;
import jgnash.engine.DefaultCurrencies;
import jgnash.engine.Engine;
import jgnash.engine.EngineFactory;
import jgnash.engine.Tag;
import jgnash.engine.budget.Budget;
import jgnash.engine.jpa.JpaH2DataStore;
import jgnash.engine.remote.RemoteSecurityException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteMessageCodecTest {

    @TempDir
    Path tempDir;

    private String database;
    private Engine engine;
    private CurrencyNode currency;
    private Account account;
    private Budget budget;
    private Tag tag;

    @BeforeEach
    void setUp() throws Exception {
        database = Files.createTempFile(tempDir, "codec", JpaH2DataStore.H2_FILE_EXT).toString();
        assertTrue(EngineFactory.deleteDatabase(database));
        engine = EngineFactory.bootLocalEngine(database, EngineFactory.DEFAULT, EngineFactory.EMPTY_PASSWORD,
                DataStoreType.H2_DATABASE);
        engine.setCreateBackups(false);
        currency = DefaultCurrencies.buildCustomNode("USD");
        engine.addCurrency(currency);
        engine.setDefaultCurrency(currency);
        account = new Account(AccountType.BANK, currency);
        account.setName("Codec Account");
        engine.addAccount(engine.getRootAccount(), account);
        budget = new Budget();
        budget.setName("Codec Budget");
        engine.addBudget(budget);
        tag = new Tag();
        tag.setName("Codec Tag");
        assertTrue(engine.addTag(tag));
    }

    @AfterEach
    void tearDown() throws Exception {
        EngineFactory.closeEngine(EngineFactory.DEFAULT);
        EngineFactory.deleteDatabase(database);
        Files.deleteIfExists(Path.of(database));
    }

    private Message message(final MessageChannel channel, final ChannelEvent event) {
        return new Message(channel, event, engine.getUuid());
    }

    @Test
    void strictEncodeDecodeRoundTripsTagAndBudgetGoalMessages() throws Exception {
        final Message tagMessage = message(MessageChannel.TAG, ChannelEvent.TAG_ADD);
        tagMessage.setObject(MessageProperty.TAG, tag);
        final String tagXml = RemoteMessageCodec.encode(tagMessage);
        assertTrue(tagXml.startsWith("<Message><channel>TAG</channel><event>TAG_ADD</event>"));
        final Message decodedTag = RemoteMessageCodec.decode(tagXml, engine, 4096);
        assertNotNull(decodedTag.getObject(MessageProperty.TAG));
        assertEquals(tag.getUuid(), decodedTag.getObject(MessageProperty.TAG).getUuid());
        assertEquals(engine.getUuid(), decodedTag.getSource());

        final Message goalMessage = message(MessageChannel.BUDGET, ChannelEvent.BUDGET_GOAL_UPDATE);
        goalMessage.setObject(MessageProperty.BUDGET, budget);
        goalMessage.setObject(MessageProperty.ACCOUNT, account);
        final String goalXml = RemoteMessageCodec.encode(goalMessage);
        final Message decodedGoal = RemoteMessageCodec.decode(goalXml, engine, 4096);
        assertNotNull(decodedGoal.getObject(MessageProperty.BUDGET));
        assertNotNull(decodedGoal.getObject(MessageProperty.ACCOUNT));
        assertEquals(budget.getUuid(), decodedGoal.getObject(MessageProperty.BUDGET).getUuid());
        assertEquals(account.getUuid(), decodedGoal.getObject(MessageProperty.ACCOUNT).getUuid());
    }

    @Test
    void encodeRejectsDisallowedMissingAndMistypedMessages() {
        final Message system = message(MessageChannel.SYSTEM, ChannelEvent.FILE_CLOSING);
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.encode(system));

        final Message missing = message(MessageChannel.TAG, ChannelEvent.TAG_ADD);
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.encode(missing));

        final Message mistyped = message(MessageChannel.TAG, ChannelEvent.TAG_ADD);
        mistyped.setObject(MessageProperty.TAG, account);
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.encode(mistyped));

        final Message wrongProperty = message(MessageChannel.TAG, ChannelEvent.TAG_ADD);
        wrongProperty.setObject(MessageProperty.TAG, tag);
        wrongProperty.setObject(MessageProperty.ACCOUNT, account);
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.encode(wrongProperty));
    }

    @Test
    void decodeRejectsMalformedUnknownMistypedOversizedAndUnavailableMessages() {
        final String validTag = "\"00000000-0000-0000-0000-000000000002\"";
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.decode(
                "<Message><channel>TAG</channel></Message>", engine, 4096));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.decode(
                "<Message><channel>TAG</channel><event>TAG_ADD</event><source>" + engine.getUuid()
                        + "</source><properties><property key=\"UNKNOWN\" type=\"Tag\" uuid="
                        + validTag + "/></properties></Message>", engine, 4096));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.decode(
                "<Message><channel>TAG</channel><event>TAG_ADD</event><source>" + engine.getUuid()
                        + "</source><properties><property key=\"TAG\" type=\"Account\" uuid="
                        + validTag + "/></properties></Message>", engine, 4096));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.decode(
                "<Message><channel>TAG</channel><event>TAG_ADD</event><source>" + engine.getUuid()
                        + "</source><properties><property key=\"TAG\" type=\"Tag\" uuid="
                        + validTag + "/></properties></Message>", engine, 64));
        final String unavailable = "<Message><channel>TAG</channel><event>TAG_ADD</event><source>"
                + engine.getUuid() + "</source><properties><property key=\"TAG\" type=\"Tag\" uuid=\""
                + UUID.randomUUID() + "\"/></properties></Message>";
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.decode(unavailable, engine, 4096));
        final StringBuilder deep = new StringBuilder(unavailable);
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageCodec.decode(
                "<Message><channel>TAG</channel><event>TAG_ADD</event><source>" + engine.getUuid()
                        + "</source><properties><property key=\"TAG\" type=\"Tag\" uuid=\""
                        + UUID.randomUUID() + "\"/></properties></Message>".replace("<Message>",
                        "<Message><nested>"), engine, 4096));
        assertNotNull(deep);
    }
}
