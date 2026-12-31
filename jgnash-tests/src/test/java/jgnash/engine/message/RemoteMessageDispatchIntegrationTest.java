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

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import jgnash.engine.Account;
import jgnash.engine.AccountType;
import jgnash.engine.CurrencyNode;
import jgnash.engine.DataStoreType;
import jgnash.engine.DefaultCurrencies;
import jgnash.engine.Engine;
import jgnash.engine.EngineFactory;
import jgnash.engine.Tag;
import jgnash.engine.budget.Budget;
import jgnash.engine.budget.BudgetGoal;
import jgnash.engine.jpa.JpaH2DataStore;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteMessageDispatchIntegrationTest {

    private static RemoteSecurityTestSupport support;

    @TempDir
    static Path tempDir;

    private RemoteLimits limits;
    private String database;
    private Engine engine;
    private CurrencyNode currency;
    private Account account;
    private Budget budget;
    private MessageBusServer server;
    private int port;
    private MessageBusClient peer;

    @BeforeAll
    static void beforeAll() throws Exception {
        support = RemoteSecurityTestSupport.create(tempDir.resolve("security"));
    }

    @BeforeEach
    void setUp() throws Exception {
        limits = RemoteLimits.builder()
                .maxConnectionsTotal(16)
                .maxConnectionsPerChannel(16)
                .maxConnectionsPerIp(16)
                .maxMessageBytes(64 * 1024)
                .handshakeTimeoutMillis(5000)
                .failedAuthBackoffBaseMillis(1)
                .failedAuthBackoffMaxMillis(1)
                .failedAuthBlockDurationMillis(1)
                .build();
        database = Files.createTempFile(tempDir, "dispatch", JpaH2DataStore.H2_FILE_EXT).toString();
        assertTrue(EngineFactory.deleteDatabase(database));
        engine = EngineFactory.bootLocalEngine(database, EngineFactory.DEFAULT, EngineFactory.EMPTY_PASSWORD,
                DataStoreType.H2_DATABASE);
        engine.setCreateBackups(false);
        currency = DefaultCurrencies.buildCustomNode("USD");
        engine.addCurrency(currency);
        engine.setDefaultCurrency(currency);
        account = new Account(AccountType.BANK, currency);
        account.setName("Dispatch Account");
        engine.addAccount(engine.getRootAccount(), account);
        budget = new Budget();
        budget.setName("Dispatch Budget");
        engine.addBudget(budget);

        port = RemoteSecurityTestSupport.freePort();
        server = new MessageBusServer(port, RemoteSecurityContext.server(
                support.serverConfig(limits, support.busPolicy())));
        assertTrue(server.startServer(DataStoreType.H2_DATABASE, database));
    }

    @AfterEach
    void tearDown() throws Exception {
        MessageBus.getInstance(EngineFactory.DEFAULT).setLocal();
        if (peer != null) {
            peer.disconnectFromServer();
            peer = null;
        }
        if (server != null) {
            server.stopServer();
            server = null;
        }
        EngineFactory.closeEngine(EngineFactory.DEFAULT);
        EngineFactory.deleteDatabase(database);
        Files.deleteIfExists(Path.of(database));
    }

    private RemoteSecurityContext clientSecurity() throws Exception {
        return RemoteSecurityContext.client(support.clientConfig(support.fullClient, limits));
    }

    @Test
    void realProducerMessagesReachPeerThroughStrictCodec() throws Exception {
        final List<Message> remoteMessages = new CopyOnWriteArrayList<>();
        final MessageListener listener = message -> {
            if (message.isRemote()) {
                remoteMessages.add(message);
            }
        };
        final MessageBus bus = MessageBus.getInstance(EngineFactory.DEFAULT);
        bus.registerListener(listener, MessageChannel.TAG, MessageChannel.BUDGET);
        peer = new MessageBusClient("localhost", port, EngineFactory.DEFAULT, clientSecurity());
        assertTrue(peer.connectToServer());
        try {
            assertTrue(bus.setRemote("localhost", port, clientSecurity()));

            final Tag tag = new Tag();
            tag.setName("Dispatch Tag");
            tag.setDescription("strict remote dispatch");
            assertTrue(engine.addTag(tag));

            await().atMost(10, TimeUnit.SECONDS).until(() -> remoteMessages.stream()
                    .anyMatch(message -> message.getChannel() == MessageChannel.TAG
                            && message.getEvent() == ChannelEvent.TAG_ADD));
            final Message remoteTag = remoteMessages.stream()
                    .filter(message -> message.getChannel() == MessageChannel.TAG
                            && message.getEvent() == ChannelEvent.TAG_ADD)
                    .findFirst().orElseThrow();
            final Tag receivedTag = remoteTag.getObject(MessageProperty.TAG);
            assertNotNull(receivedTag);
            assertEquals(tag.getUuid(), receivedTag.getUuid());
            assertEquals("Dispatch Tag", receivedTag.getName());
            assertEquals(engine.getUuid(), remoteTag.getSource());

            final BudgetGoal goal = new BudgetGoal();
            goal.setGoal(1, 1, new BigDecimal("100.00"), false);
            engine.updateBudgetGoals(budget, account, goal);

            await().atMost(10, TimeUnit.SECONDS).until(() -> remoteMessages.stream()
                    .anyMatch(message -> message.getChannel() == MessageChannel.BUDGET
                            && message.getEvent() == ChannelEvent.BUDGET_GOAL_UPDATE));
            final Message remoteGoal = remoteMessages.stream()
                    .filter(message -> message.getChannel() == MessageChannel.BUDGET
                            && message.getEvent() == ChannelEvent.BUDGET_GOAL_UPDATE)
                    .findFirst().orElseThrow();
            final Budget receivedBudget = remoteGoal.getObject(MessageProperty.BUDGET);
            final Account receivedAccount = remoteGoal.getObject(MessageProperty.ACCOUNT);
            assertNotNull(receivedBudget);
            assertNotNull(receivedAccount);
            assertEquals(budget.getUuid(), receivedBudget.getUuid());
            assertEquals(account.getUuid(), receivedAccount.getUuid());
            assertEquals(engine.getUuid(), remoteGoal.getSource());
        } finally {
            bus.setLocal();
            peer.disconnectFromServer();
            peer = null;
            bus.unregisterListener(listener, MessageChannel.TAG, MessageChannel.BUDGET);
        }
    }
}
