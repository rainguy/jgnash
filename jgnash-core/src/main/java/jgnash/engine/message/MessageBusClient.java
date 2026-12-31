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
package jgnash.engine.message;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import jgnash.engine.Account;
import jgnash.engine.CommodityNode;
import jgnash.engine.Config;
import jgnash.engine.DataStoreType;
import jgnash.engine.Engine;
import jgnash.engine.EngineFactory;
import jgnash.engine.ExchangeRate;
import jgnash.engine.Tag;
import jgnash.engine.Transaction;
import jgnash.engine.budget.Budget;
import jgnash.engine.recurring.Reminder;
import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteClientConnection;
import jgnash.engine.remote.RemoteClientDelegate;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteLimits;
import jgnash.engine.remote.RemoteMessageXmlValidator;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteProtocol;
import jgnash.engine.remote.RemoteSecurityConfig;
import jgnash.engine.remote.RemoteSecurityContext;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.engine.remote.RemoteSession;
import jgnash.util.DefaultDaemonThreadFactory;

/**
 * Secure message bus client for remote connections.
 *
 * @author Craig Cavanaugh
 */
class MessageBusClient {

    private static final Logger logger = Logger.getLogger(MessageBusClient.class.getName());

    private static final int SESSION_ID_PREFIX_BYTES = RemoteProtocol.TOKEN_HEX_LENGTH + 1;
    private static final int MAX_PENDING_MESSAGES = 256;

    private final String host;
    private final int port;
    private final String name;
    private final RemoteSecurityContext security;
    private final RemoteLimits limits;
    private final ThreadPoolExecutor executorService = new ThreadPoolExecutor(1, 1, 0L,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(MAX_PENDING_MESSAGES),
            new DefaultDaemonThreadFactory("MessageBus Client"),
            new ThreadPoolExecutor.AbortPolicy());

    private final CountDownLatch metadataLatch = new CountDownLatch(1);
    private final CountDownLatch shutdownAck = new CountDownLatch(1);

    private volatile RemoteClientConnection connection;
    private volatile String dataBasePath;
    private volatile DataStoreType dataBaseType;
    private volatile String ownSessionId;
    private volatile boolean closed;
    private volatile boolean shutdownOk;
    private final AtomicBoolean sessionTerminated = new AtomicBoolean();

    static {
        logger.setLevel(Level.INFO);
    }

    MessageBusClient(final String host, final int port, final String name,
                     final RemoteSecurityContext security) {
        this.host = host;
        this.port = port;
        this.name = name;
        this.security = Objects.requireNonNull(security, "security");
        this.limits = security.limits();
    }

    String getDataBasePath() {
        return dataBasePath;
    }

    DataStoreType getDataStoreType() {
        return dataBaseType;
    }

    boolean awaitMetadata(final long timeoutMillis) {
        try {
            metadataLatch.await(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !closed && dataBasePath != null && dataBaseType != null;
    }

    boolean connectToServer() {
        if (security.role() != RemoteSecurityConfig.Role.CLIENT) {
            logger.severe("Message bus client requires a client security context");
            return false;
        }
        final RemoteClientConnection newConnection = new RemoteClientConnection(security, host, port,
                RemoteChannel.BUS, new MessageBusClientDelegate());
        if (newConnection.connect()) {
            connection = newConnection;
            logger.info("Securely connected to remote message server");
            return true;
        }
        newConnection.close();
        return false;
    }

    void disconnectFromServer() {
        sessionTerminated.set(true);
        final RemoteClientConnection current = connection;
        connection = null;
        if (current != null) {
            current.close();
        }
        executorService.shutdownNow();
        closed = true;
        metadataLatch.countDown();
        shutdownAck.countDown();
    }

    private void signalMetadata() {
        if (dataBasePath != null && dataBaseType != null) {
            metadataLatch.countDown();
        }
    }

    boolean requestShutdown(final long timeoutMillis) {
        final RemoteClientConnection current = connection;
        if (current == null || !current.isConnected()) {
            return false;
        }
        try {
            current.send(RemoteOpcodes.BUS_SHUTDOWN, new byte[0]);
        } catch (final RemoteSecurityException e) {
            logger.log(Level.WARNING, "Unable to send authenticated shutdown request: " + e.getMessage());
            return false;
        }
        try {
            final boolean signalled = shutdownAck.await(timeoutMillis, TimeUnit.MILLISECONDS);
            return signalled && shutdownOk;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    void sendRemoteMessage(final Message message) {
        try {
            RemoteMessageXmlValidator.validateRemoteMessage(message.getChannel(), message.getEvent(),
                    message.propertyKeys());
        } catch (final RemoteSecurityException e) {
            logger.log(Level.FINE, "Local-only or non-remote message was not sent: {0}", message.getEvent());
            return;
        }
        final String xml;
        try {
            xml = RemoteMessageCodec.encode(message);
        } catch (final RemoteSecurityException e) {
            logger.log(Level.FINE, "Local-only or non-remote message was not sent: {0}", message.getEvent());
            return;
        }
        if (xml.getBytes(StandardCharsets.UTF_8).length + SESSION_ID_PREFIX_BYTES > limits.maxMessageBytes()) {
            logger.warning("Remote message exceeds the configured maximum size and was not sent");
            return;
        }
        final RemoteClientConnection current = connection;
        if (current == null || !current.isConnected()) {
            logger.fine("Remote message bus connection is not open");
            return;
        }
        try {
            current.send(RemoteOpcodes.BUS_MESSAGE, RemoteProtocol.payloadUtf8(xml));
            logger.log(Level.FINE, "sent: {0}", xml);
        } catch (final RemoteSecurityException e) {
            logger.log(Level.WARNING, "Unable to send remote message: " + e.getMessage());
        }
    }

    private void shutdownLocalEngine() {
        logger.info("Server is shutting down; closing the remote engine");
        EngineFactory.closeEngine(name);
    }

    private boolean processRemoteXml(final String xml) {
        if (closed || sessionTerminated.get()) {
            return true;
        }
        try {
            final RemoteMessageXmlValidator.ParsedMessage parsed =
                    RemoteMessageXmlValidator.parseMessageXml(xml, limits.maxMessageBytes());
            final Engine engine = EngineFactory.getEngine(name);
            if (engine == null) {
                logger.fine("No engine is open for remote message refresh");
                return true;
            }
            final Message message = RemoteMessageCodec.decode(parsed, engine);
            return processRemoteMessage(message, engine);
        } catch (final RemoteSecurityException e) {
            logger.warning("Rejected malformed remote message XML");
            return true;
        } catch (final RuntimeException e) {
            logger.log(Level.WARNING, "Unable to process remote message XML: " + e.getClass().getSimpleName());
            return true;
        }
    }

    private final class MessageBusClientDelegate implements RemoteClientDelegate {

        @Override
        public void onConnected(final RemoteSession session) {
            ownSessionId = session.getSessionId();
            sessionTerminated.set(false);
        }

        @Override
        public void onFrame(final RemoteSession session, final RemoteFrame frame) {
            if (closed || sessionTerminated.get()) {
                return;
            }
            try {
                if (RemoteOpcodes.isHeartbeat(frame.opcode())) {
                    return;
                }
                switch (frame.opcode()) {
                    case RemoteOpcodes.BUS_DATABASE -> {
                        dataBasePath = RemoteProtocol.decodeUtf8(frame.payload(), limits.maxMessageBytes());
                        logger.log(Level.FINE, "Remote data path is: {0}", dataBasePath);
                        signalMetadata();
                    }
                    case RemoteOpcodes.BUS_TYPE -> {
                        final String typeName = RemoteProtocol.decodeUtf8(frame.payload(), limits.maxMessageBytes());
                        try {
                            dataBaseType = DataStoreType.valueOf(typeName);
                        } catch (final IllegalArgumentException e) {
                            throw new RemoteSecurityException("Unknown remote data store type");
                        }
                        logger.log(Level.FINE, "Remote data store type is: {0}", dataBaseType.name());
                        signalMetadata();
                    }
                    case RemoteOpcodes.BUS_MESSAGE -> handleMessage(session, frame);
                    case RemoteOpcodes.BUS_SHUTTING_DOWN -> {
                        if (frame.payload().length != 0) {
                            throw new RemoteSecurityException("Malformed shutdown broadcast");
                        }
                        logger.info("Remote server is shutting down");
                        Thread.ofVirtual().name("jGnash Remote Shutdown Close").start(
                                MessageBusClient.this::shutdownLocalEngine);
                    }
                    case RemoteOpcodes.BUS_SHUTDOWN_ACK -> {
                        final String response = RemoteProtocol.decodeUtf8(frame.payload(), limits.maxMessageBytes());
                        if (!"OK".equals(response) && !"DENIED".equals(response)) {
                            throw new RemoteSecurityException("Invalid shutdown acknowledgement");
                        }
                        shutdownOk = "OK".equals(response);
                        shutdownAck.countDown();
                    }
                    default -> throw new RemoteSecurityException("Unsupported message bus opcode");
                }
            } catch (final RemoteSecurityException e) {
                failProtocol(session, e.getMessage());
            } catch (final RuntimeException e) {
                failProtocol(session, "Malformed message bus frame");
            }
        }

        private void failProtocol(final RemoteSession session, final String message) {
            sessionTerminated.set(true);
            session.failProtocol(message);
        }

        private void handleMessage(final RemoteSession session, final RemoteFrame frame) throws RemoteSecurityException {
            if (closed || sessionTerminated.get() || !session.isOpen()) {
                return;
            }
            final String payload = RemoteProtocol.decodeUtf8(frame.payload(), limits.maxMessageBytes());
            final int separator = payload.indexOf(' ');
            if (separator <= 0 || separator == payload.length() - 1) {
                throw new RemoteSecurityException("Malformed message bus broadcast");
            }
            final String originSessionId = payload.substring(0, separator);
            RemoteProtocol.validateSessionId(originSessionId);
            final String xml = payload.substring(separator + 1);
            if (originSessionId.equals(ownSessionId)) {
                return; // never re-apply our own message, regardless of Message.source
            }
            try {
                executorService.execute(() -> {
                    if (closed || sessionTerminated.get()) {
                        return;
                    }
                    if (!processRemoteXml(xml) && !closed && !sessionTerminated.get() && session.isOpen()) {
                        sessionTerminated.set(true);
                        session.failOverload("Message bus listener handoff queue is full");
                    }
                });
            } catch (final RejectedExecutionException e) {
                if (!sessionTerminated.get() && !executorService.isShutdown() && session.isOpen()) {
                    sessionTerminated.set(true);
                    session.failOverload("Message bus client ingress queue is full");
                }
            }
        }

        @Override
        public void onClosed(final RemoteSession session) {
            sessionTerminated.set(true);
            closed = true;
            executorService.shutdownNow();
            metadataLatch.countDown();
            shutdownAck.countDown();
        }
    }

    /**
     * Takes a remote message and forces remote updates before sending the message to the MessageBus to notify UI
     * components of changes.
     *
     * @param message Message to process and send
     */
    private boolean processRemoteMessage(final Message message, final Engine engine) {
        try {
            RemoteMessageXmlValidator.validateRemoteMessage(message.getChannel(), message.getEvent(),
                    message.propertyKeys());
        } catch (final RemoteSecurityException e) {
            logger.warning("Rejected remote message that is not allowed for remote delivery");
            return true;
        }
        logger.fine("processing a remote message");

        if (message.getChannel() == MessageChannel.ACCOUNT) {
            final Account account = message.getObject(MessageProperty.ACCOUNT);
            switch (message.getEvent()) {
                case ACCOUNT_ADD:
                case ACCOUNT_REMOVE:
                    engine.refresh(account);
                    message.setObject(MessageProperty.ACCOUNT, engine.getAccountByUuid(account.getUuid()));
                    engine.refresh(account.getParent());
                    break;
                case ACCOUNT_MODIFY:
                case ACCOUNT_SECURITY_ADD:
                case ACCOUNT_SECURITY_REMOVE:
                case ACCOUNT_VISIBILITY_CHANGE:
                    engine.refresh(account);
                    message.setObject(MessageProperty.ACCOUNT, engine.getAccountByUuid(account.getUuid()));
                    break;
                default:
                    break;
            }
        }

        if (message.getChannel() == MessageChannel.BUDGET) {
            final Budget budget = message.getObject(MessageProperty.BUDGET);
            switch (message.getEvent()) {
                case BUDGET_ADD:
                case BUDGET_UPDATE:
                case BUDGET_REMOVE:
                case BUDGET_GOAL_UPDATE:
                    engine.refresh(budget);
                    message.setObject(MessageProperty.BUDGET, engine.getBudgetByUuid(budget.getUuid()));
                    if (message.getEvent() == ChannelEvent.BUDGET_GOAL_UPDATE) {
                        final Account account = message.getObject(MessageProperty.ACCOUNT);
                        engine.refresh(account);
                        message.setObject(MessageProperty.ACCOUNT, engine.getAccountByUuid(account.getUuid()));
                    }
                    break;
                default:
                    break;
            }
        }

        if (message.getChannel() == MessageChannel.COMMODITY) {
            switch (message.getEvent()) {
                case CURRENCY_ADD:
                case CURRENCY_MODIFY:
                    final CommodityNode currency = message.getObject(MessageProperty.COMMODITY);
                    engine.refresh(currency);
                    message.setObject(MessageProperty.COMMODITY, engine.getCurrencyNodeByUuid(currency.getUuid()));
                    break;
                case SECURITY_ADD:
                case SECURITY_MODIFY:
                case SECURITY_HISTORY_ADD:
                case SECURITY_HISTORY_REMOVE:
                case SECURITY_HISTORY_EVENT_ADD:
                case SECURITY_HISTORY_EVENT_REMOVE:
                    final CommodityNode node = message.getObject(MessageProperty.COMMODITY);
                    engine.refresh(node);
                    message.setObject(MessageProperty.COMMODITY, engine.getSecurityNodeByUuid(node.getUuid()));
                    break;
                case EXCHANGE_RATE_ADD:
                case EXCHANGE_RATE_REMOVE:
                    final ExchangeRate rate = message.getObject(MessageProperty.EXCHANGE_RATE);
                    engine.refresh(rate);
                    message.setObject(MessageProperty.EXCHANGE_RATE, engine.getExchangeRateByUuid(rate.getUuid()));
                    break;
                default:
                    break;
            }
        }

        if (message.getChannel() == MessageChannel.CONFIG && message.getEvent() == ChannelEvent.CONFIG_MODIFY) {
            final Config config = message.getObject(MessageProperty.CONFIG);
            engine.refresh(config);
            message.setObject(MessageProperty.CONFIG, engine.getStoredObjectByUuid(Config.class, config.getUuid()));
        }

        if (message.getChannel() == MessageChannel.REMINDER) {
            switch (message.getEvent()) {
                case REMINDER_ADD:
                case REMINDER_REMOVE:
                case REMINDER_UPDATE:
                    final Reminder reminder = message.getObject(MessageProperty.REMINDER);
                    engine.refresh(reminder);
                    message.setObject(MessageProperty.REMINDER, engine.getReminderByUuid(reminder.getUuid()));
                    break;
                default:
                    break;
            }
        }

        if (message.getChannel() == MessageChannel.TAG) {
            final Tag tag = message.getObject(MessageProperty.TAG);
            engine.refresh(tag);
            message.setObject(MessageProperty.TAG,
                    engine.getStoredObjectByUuid(Tag.class, tag.getUuid()));
        }

        if (message.getChannel() == MessageChannel.TRANSACTION) {
            switch (message.getEvent()) {
                case TRANSACTION_ADD:
                case TRANSACTION_REMOVE:
                    final Transaction transaction = message.getObject(MessageProperty.TRANSACTION);
                    engine.refresh(transaction);
                    message.setObject(MessageProperty.TRANSACTION, engine.getTransactionByUuid(transaction.getUuid()));

                    final Account account = message.getObject(MessageProperty.ACCOUNT);
                    engine.refresh(account);
                    message.setObject(MessageProperty.ACCOUNT, engine.getAccountByUuid(account.getUuid()));
                    break;
                default:
                    break;
            }
        }

        /* Flag the message as remote */
        message.setRemote();

        logger.fine("fire remote message");
        return MessageBus.getInstance(name).fireRemoteEvent(message);
    }
}
