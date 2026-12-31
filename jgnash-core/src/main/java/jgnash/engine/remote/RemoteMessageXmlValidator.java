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
package jgnash.engine.remote;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import jgnash.engine.message.ChannelEvent;
import jgnash.engine.message.MessageChannel;
import jgnash.engine.message.MessageProperty;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * Bounded, entity-safe structural and authorization validation of message bus XML payloads.
 *
 * <p>Only explicit remote data-refresh channel/event/property combinations are accepted.
 * Local-only lifecycle channels (including {@code SYSTEM}) are never valid over the bus.
 */
public final class RemoteMessageXmlValidator {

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

    public static void validateMessageXml(final String xml) throws RemoteSecurityException {
        if (xml == null || xml.isEmpty()) {
            throw new RemoteSecurityException("Message bus payload is empty");
        }
        try {
            final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            final DocumentBuilder builder = factory.newDocumentBuilder();
            final Document document = builder.parse(new InputSource(new StringReader(xml)));
            final Element root = document.getDocumentElement();
            if (root == null || !"Message".equals(root.getTagName())) {
                throw new RemoteSecurityException("Message bus payload is not a Message document");
            }
            final List<String> channels = collectText(root, "channel");
            final List<String> events = collectText(root, "event");
            final List<String> properties = collectText(root, "MessageProperty");
            if (channels.size() != 1 || events.size() != 1) {
                throw new RemoteSecurityException("Message bus payload must declare exactly one channel and event");
            }
            validateRemoteMessage(channels.get(0), events.get(0), properties);
        } catch (final ParserConfigurationException | SAXException | IOException e) {
            throw new RemoteSecurityException("Invalid message bus XML payload", e);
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
        final Set<String> actualProperties = new java.util.HashSet<>(properties);
        if (!actualProperties.equals(requiredProperties)) {
            throw new RemoteSecurityException(
                    "Message bus properties are not valid for " + channel + "/" + event);
        }
    }

    private static Set<String> requiredProperties(final String channel, final String event) {
        return switch (channel) {
            case "ACCOUNT" -> switch (event) {
                case "ACCOUNT_SECURITY_ADD", "ACCOUNT_SECURITY_REMOVE" -> Set.of("ACCOUNT", "COMMODITY");
                default -> Set.of("ACCOUNT");
            };
            case "BUDGET" -> Set.of("BUDGET");
            case "COMMODITY" -> event.startsWith("EXCHANGE_RATE_")
                    ? Set.of("EXCHANGE_RATE") : Set.of("COMMODITY");
            case "CONFIG" -> Set.of("CONFIG");
            case "REMINDER" -> Set.of("REMINDER");
            case "TAG" -> Set.of("TAG");
            case "TRANSACTION" -> Set.of("TRANSACTION", "ACCOUNT");
            default -> Set.of();
        };
    }

    private static List<String> collectText(final Element root, final String tagName) {
        final List<String> values = new ArrayList<>();
        collectText(root, tagName, values);
        return values;
    }

    private static void collectText(final Element element, final String tagName, final List<String> values) {
        final NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            final Node child = children.item(i);
            if (child instanceof Element childElement) {
                if (tagName.equals(childElement.getTagName())) {
                    values.add(childElement.getTextContent().trim());
                }
                collectText(childElement, tagName, values);
            }
        }
    }
}
