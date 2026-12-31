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
package jgnash.engine.remote;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;

import jgnash.engine.Account;
import jgnash.engine.Config;
import jgnash.engine.CurrencyNode;
import jgnash.engine.ExchangeRate;
import jgnash.engine.SecurityNode;
import jgnash.engine.StoredObject;
import jgnash.engine.Tag;
import jgnash.engine.Transaction;
import jgnash.engine.budget.Budget;
import jgnash.engine.message.ChannelEvent;
import jgnash.engine.message.MessageChannel;
import jgnash.engine.message.MessageProperty;
import jgnash.engine.recurring.Reminder;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Bounded, entity-safe strict schema validation of message bus XML payloads.
 *
 * <p>Only explicit remote data-refresh channel/event/property combinations are accepted.
 * Local-only lifecycle channels (including {@code SYSTEM}) are never valid over the bus.
 * The XML grammar is positional and bounded: a single {@code Message} root containing
 * exactly {@code channel}, {@code event}, {@code source}, and {@code properties} in that
 * order, with typed and duplicate-free {@code property} entries.
 */
public final class RemoteMessageXmlValidator {

    private static final int DEFAULT_MAX_XML_BYTES = 32_768;
    private static final int MAX_DEPTH = 4;
    private static final int MAX_ELEMENTS = 32;
    private static final int MAX_PROPERTIES = 8;
    private static final int MAX_FIELD_CHARS = 128;

    private static final Map<String, Set<String>> ALLOWED_EVENTS = Map.of(
            "ACCOUNT", Set.of(
                    "ACCOUNT_ADD", "ACCOUNT_ATTRIBUTE_MODIFY", "ACCOUNT_MODIFY", "ACCOUNT_REMOVE",
                    "ACCOUNT_SECURITY_ADD", "ACCOUNT_SECURITY_REMOVE", "ACCOUNT_VISIBILITY_CHANGE"),
            "BUDGET", Set.of(
                    "BUDGET_ADD", "BUDGET_GOAL_UPDATE", "BUDGET_UPDATE", "BUDGET_REMOVE"),
            "COMMODITY", Set.of(
                    "CURRENCY_ADD", "CURRENCY_MODIFY", "CURRENCY_REMOVE", "SECURITY_ADD", "SECURITY_MODIFY",
                    "SECURITY_REMOVE", "SECURITY_HISTORY_ADD", "SECURITY_HISTORY_REMOVE",
                    "SECURITY_HISTORY_EVENT_ADD", "SECURITY_HISTORY_EVENT_REMOVE", "EXCHANGE_RATE_ADD",
                    "EXCHANGE_RATE_REMOVE"),
            "CONFIG", Set.of("CONFIG_MODIFY"),
            "REMINDER", Set.of("REMINDER_ADD", "REMINDER_REMOVE", "REMINDER_UPDATE"),
            "TAG", Set.of("TAG_ADD", "TAG_MODIFY", "TAG_REMOVE"),
            "TRANSACTION", Set.of("TRANSACTION_ADD", "TRANSACTION_REMOVE"));

    private RemoteMessageXmlValidator() {
    }

    public record PropertyRef(MessageProperty key, String type, UUID uuid) {
    }

    public record ParsedMessage(MessageChannel channel, ChannelEvent event, String source,
                                List<PropertyRef> properties) {
    }

    public static void validateMessageXml(final String xml) throws RemoteSecurityException {
        parseMessageXml(xml, DEFAULT_MAX_XML_BYTES);
    }

    public static ParsedMessage parseMessageXml(final String xml, final int maxBytes) throws RemoteSecurityException {
        if (xml == null || xml.isEmpty()) {
            throw new RemoteSecurityException("Message bus payload is empty");
        }
        if (maxBytes < 1 || xml.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new RemoteSecurityException("Message bus payload exceeds the configured maximum");
        }
        final StrictHandler handler = new StrictHandler();
        try {
            final SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setXIncludeAware(false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            final SAXParser parser = factory.newSAXParser();
            parser.parse(new InputSource(new StringReader(xml)), handler);
        } catch (final ParserConfigurationException | SAXException | IOException e) {
            throw new RemoteSecurityException("Invalid message bus XML payload", e);
        }
        if (!handler.complete()) {
            throw new RemoteSecurityException("Incomplete message bus XML payload");
        }

        final MessageChannel channel;
        final ChannelEvent event;
        try {
            channel = MessageChannel.valueOf(handler.channel);
            event = ChannelEvent.valueOf(handler.event);
        } catch (final IllegalArgumentException | NullPointerException e) {
            throw new RemoteSecurityException("Message bus payload declares an unknown channel or event");
        }
        validateSource(handler.source);
        final List<PropertyRef> properties = new ArrayList<>();
        final Set<MessageProperty> keys = new HashSet<>();
        for (final RawProperty raw : handler.properties) {
            final MessageProperty key;
            try {
                key = MessageProperty.valueOf(raw.key());
            } catch (final IllegalArgumentException | NullPointerException e) {
                throw new RemoteSecurityException("Message bus payload declares an unknown property");
            }
            if (!keys.add(key)) {
                throw new RemoteSecurityException("Message bus payload contains duplicate properties");
            }
            final String expectedType = expectedPropertyType(channel, event, key);
            if (!expectedType.equals(raw.type())) {
                throw new RemoteSecurityException("Message bus property type is not valid for " + channel + "/" + event);
            }
            properties.add(new PropertyRef(key, expectedType, parseUuid(raw.uuid(), "Message bus property")));
        }
        validateRemoteMessage(channel.name(), event.name(),
                properties.stream().map(property -> property.key().name()).toList());
        return new ParsedMessage(channel, event, handler.source, List.copyOf(properties));
    }

    public static void validateSource(final String source) throws RemoteSecurityException {
        parseUuid(source, "Message source");
    }

    private static UUID parseUuid(final String value, final String label) throws RemoteSecurityException {
        if (value == null || value.length() != 36) {
            throw new RemoteSecurityException(label + " is not a valid identifier");
        }
        try {
            final UUID uuid = UUID.fromString(value);
            if (!uuid.toString().equals(value)) {
                throw new RemoteSecurityException(label + " is not a valid identifier");
            }
            return uuid;
        } catch (final IllegalArgumentException e) {
            throw new RemoteSecurityException(label + " is not a valid identifier", e);
        }
    }

    public static void validateRemoteMessage(final MessageChannel channel, final ChannelEvent event)
            throws RemoteSecurityException {
        if (channel == null || event == null) {
            throw new RemoteSecurityException("Message bus payload is missing channel or event");
        }
        validateRemoteMessage(channel.name(), event.name(), List.of());
    }

    public static void validateRemoteMessage(final MessageChannel channel, final ChannelEvent event,
                                             final Set<MessageProperty> properties) throws RemoteSecurityException {
        if (channel == null || event == null) {
            throw new RemoteSecurityException("Message bus payload is missing channel or event");
        }
        final List<String> names = properties == null ? List.of()
                : properties.stream().map(Enum::name).toList();
        validateRemoteMessage(channel.name(), event.name(), names);
    }

    private static void validateRemoteMessage(final String channel, final String event,
                                              final List<String> properties) throws RemoteSecurityException {
        final Set<String> allowedEvents = ALLOWED_EVENTS.get(channel);
        if (allowedEvents == null) {
            throw new RemoteSecurityException("Message bus channel is not valid for remote delivery: " + channel);
        }
        if (!allowedEvents.contains(event)) {
            throw new RemoteSecurityException("Message bus event is not valid for channel " + channel + ": " + event);
        }
        final Set<String> requiredProperties = requiredProperties(channel, event);
        final Set<String> actualProperties = new HashSet<>(properties);
        if (actualProperties.size() != properties.size()) {
            throw new RemoteSecurityException("Message bus payload contains duplicate properties");
        }
        if (!actualProperties.equals(requiredProperties)) {
            throw new RemoteSecurityException(
                    "Message bus properties are not valid for " + channel + "/" + event);
        }
    }

    public static String expectedPropertyType(final MessageChannel channel, final ChannelEvent event,
                                              final MessageProperty key) throws RemoteSecurityException {
        if (channel == null || event == null || key == null) {
            throw new RemoteSecurityException("Message bus payload is missing channel, event, or property");
        }
        final Set<String> required = requiredProperties(channel.name(), event.name());
        if (!required.contains(key.name())) {
            throw new RemoteSecurityException("Message bus property is not valid for " + channel + "/" + event);
        }
        return switch (key) {
            case ACCOUNT -> "Account";
            case BUDGET -> "Budget";
            case COMMODITY -> channel == MessageChannel.ACCOUNT ? "SecurityNode"
                    : event.name().startsWith("CURRENCY_") ? "CurrencyNode" : "SecurityNode";
            case CONFIG -> "Config";
            case EXCHANGE_RATE -> "ExchangeRate";
            case REMINDER -> "Reminder";
            case TAG -> "Tag";
            case TRANSACTION -> "Transaction";
        };
    }

    public static Class<? extends StoredObject> expectedPropertyClass(final MessageChannel channel,
                                                                      final ChannelEvent event,
                                                                      final MessageProperty key)
            throws RemoteSecurityException {
        return switch (expectedPropertyType(channel, event, key)) {
            case "Account" -> Account.class;
            case "Budget" -> Budget.class;
            case "CurrencyNode" -> CurrencyNode.class;
            case "SecurityNode" -> SecurityNode.class;
            case "Config" -> Config.class;
            case "ExchangeRate" -> ExchangeRate.class;
            case "Reminder" -> Reminder.class;
            case "Tag" -> Tag.class;
            case "Transaction" -> Transaction.class;
            default -> throw new RemoteSecurityException("Unsupported remote message property type");
        };
    }

    private static Set<String> requiredProperties(final String channel, final String event) {
        return switch (channel) {
            case "ACCOUNT" -> switch (event) {
                case "ACCOUNT_SECURITY_ADD", "ACCOUNT_SECURITY_REMOVE" -> Set.of("ACCOUNT", "COMMODITY");
                default -> Set.of("ACCOUNT");
            };
            case "BUDGET" -> switch (event) {
                case "BUDGET_GOAL_UPDATE" -> Set.of("BUDGET", "ACCOUNT");
                default -> Set.of("BUDGET");
            };
            case "COMMODITY" -> event.startsWith("EXCHANGE_RATE_")
                    ? Set.of("EXCHANGE_RATE") : Set.of("COMMODITY");
            case "CONFIG" -> Set.of("CONFIG");
            case "REMINDER" -> Set.of("REMINDER");
            case "TAG" -> Set.of("TAG");
            case "TRANSACTION" -> Set.of("TRANSACTION", "ACCOUNT");
            default -> Set.of();
        };
    }

    private record RawProperty(String key, String type, String uuid) {
    }

    private static final class StrictHandler extends DefaultHandler {
        private static SAXException invalid(final String message) {
            return new SAXException(new RemoteSecurityException(message));
        }

        private int depth;
        private int elements;
        private int nextChild;
        private boolean rootSeen;
        private boolean rootClosed;
        private String channel;
        private String event;
        private String source;
        private boolean propertiesSeen;
        private final List<RawProperty> properties = new ArrayList<>();
        private String leafName;
        private StringBuilder leafText;
        private RawProperty pendingProperty;

        @Override
        public void startElement(final String uri, final String localName, final String qName,
                                 final Attributes attributes) throws SAXException {
            if (rootClosed) {
                throw invalid("Message bus payload contains trailing elements");
            }
            depth++;
            elements++;
            if (depth > MAX_DEPTH || elements > MAX_ELEMENTS) {
                throw invalid("Message bus payload exceeds structural bounds");
            }
            if (depth == 1) {
                if (!"Message".equals(qName) || attributes.getLength() != 0 || rootSeen) {
                    throw invalid("Message bus payload is not a strict Message document");
                }
                rootSeen = true;
                return;
            }
            if (depth == 2) {
                final int index = childIndex(qName);
                if (index != nextChild) {
                    throw invalid("Message bus payload fields are out of order or duplicated");
                }
                nextChild++;
                if (attributes.getLength() != 0) {
                    throw invalid("Message bus payload field must not have attributes");
                }
                switch (qName) {
                    case "channel", "event", "source" -> {
                        leafName = qName;
                        leafText = new StringBuilder();
                    }
                    case "properties" -> propertiesSeen = true;
                    default -> throw invalid("Unknown message bus payload element");
                }
                return;
            }
            if (depth == 3 && propertiesSeen && "property".equals(qName)) {
                if (properties.size() >= MAX_PROPERTIES) {
                    throw invalid("Message bus payload contains too many properties");
                }
                if (attributes.getLength() != 3) {
                    throw invalid("Message bus property attributes are invalid");
                }
                final String key = attributes.getValue("key");
                final String type = attributes.getValue("type");
                final String uuid = attributes.getValue("uuid");
                if (key == null || type == null || uuid == null) {
                    throw invalid("Message bus property attributes are invalid");
                }
                for (int i = 0; i < attributes.getLength(); i++) {
                    final String name = attributes.getQName(i);
                    if (!"key".equals(name) && !"type".equals(name) && !"uuid".equals(name)) {
                        throw invalid("Unknown message bus property attribute");
                    }
                }
                pendingProperty = new RawProperty(key, type, uuid);
                return;
            }
            throw invalid("Unknown message bus payload element or position");
        }

        @Override
        public void characters(final char[] ch, final int start, final int length) throws SAXException {
            if (length == 0) {
                return;
            }
            if (leafName != null) {
                if (leafText.length() + length > MAX_FIELD_CHARS) {
                    throw invalid("Message bus payload field exceeds maximum length");
                }
                leafText.append(ch, start, length);
                return;
            }
            if (pendingProperty != null) {
                throw invalid("Message bus property must be an empty element");
            }
            for (int i = start; i < start + length; i++) {
                if (!Character.isWhitespace(ch[i])) {
                    throw invalid("Unexpected text in message bus payload");
                }
            }
        }

        @Override
        public void endElement(final String uri, final String localName, final String qName) throws SAXException {
            if (depth == 3 && pendingProperty != null) {
                properties.add(pendingProperty);
                pendingProperty = null;
            } else if (depth == 2 && leafName != null) {
                final String value = leafText.toString();
                if (value.isEmpty() || !value.equals(value.trim())) {
                    throw invalid("Message bus payload field is empty or padded");
                }
                switch (leafName) {
                    case "channel" -> channel = value;
                    case "event" -> event = value;
                    case "source" -> source = value;
                }
                leafName = null;
                leafText = null;
            } else if (depth == 2 && "properties".equals(qName)) {
                // completed exact properties container
            } else if (depth != 1 && depth != 2) {
                throw invalid("Unexpected closing message bus payload element");
            }
            depth--;
            if (depth == 0) {
                rootClosed = true;
            }
        }

        private int childIndex(final String name) throws SAXException {
            return switch (name) {
                case "channel" -> 0;
                case "event" -> 1;
                case "source" -> 2;
                case "properties" -> 3;
                default -> throw invalid("Unknown message bus payload element");
            };
        }

        boolean complete() {
            return rootSeen && rootClosed && nextChild == 4 && propertiesSeen
                    && channel != null && event != null && source != null;
        }
    }
}
