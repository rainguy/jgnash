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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import jgnash.engine.Engine;
import jgnash.engine.StoredObject;
import jgnash.engine.remote.RemoteMessageXmlValidator;
import jgnash.engine.remote.RemoteSecurityException;

/**
 * Narrowly typed codec for remote message bus notifications.
 *
 * <p>Only the explicit remote-refresh channel/event combinations are serialized. Message
 * properties are encoded as bounded property key/type/UUID references and decoded by looking
 * up the exact property type in the receiving engine, avoiding generic object deserialization
 * or class-name resolution from remote XML.
 */
public final class RemoteMessageCodec {

    private static final int MAX_MESSAGE_PROPERTIES = 8;

    private RemoteMessageCodec() {
    }

    public static String encode(final Message message) throws RemoteSecurityException {
        if (message == null) {
            throw new RemoteSecurityException("Message is missing");
        }
        final MessageChannel channel = message.getChannel();
        final ChannelEvent event = message.getEvent();
        RemoteMessageXmlValidator.validateRemoteMessage(channel, event, message.propertyKeys());
        RemoteMessageXmlValidator.validateSource(message.getSource());
        final List<MessageProperty> keys = new ArrayList<>(message.propertyKeys());
        keys.sort(Comparator.comparing(Enum::name));
        if (keys.isEmpty() || keys.size() > MAX_MESSAGE_PROPERTIES) {
            throw new RemoteSecurityException("Message properties are not valid for remote delivery");
        }
        final StringBuilder xml = new StringBuilder(256);
        xml.append("<Message><channel>").append(channel.name())
                .append("</channel><event>").append(event.name())
                .append("</event><source>").append(message.getSource())
                .append("</source><properties>");
        for (final MessageProperty key : keys) {
            final StoredObject value = message.getObject(key);
            if (value == null) {
                throw new RemoteSecurityException("Message property value is missing");
            }
            final String type = RemoteMessageXmlValidator.expectedPropertyType(channel, event, key);
            final Class<? extends StoredObject> expectedClass =
                    RemoteMessageXmlValidator.expectedPropertyClass(channel, event, key);
            if (!expectedClass.isInstance(value)) {
                throw new RemoteSecurityException("Message property type is not valid for " + channel + "/" + event);
            }
            xml.append("<property key=\"").append(key.name())
                    .append("\" type=\"").append(type)
                    .append("\" uuid=\"").append(value.getUuid())
                    .append("\"/>");
        }
        xml.append("</properties></Message>");
        return xml.toString();
    }

    public static Message decode(final String xml, final Engine engine, final int maxMessageBytes)
            throws RemoteSecurityException {
        final RemoteMessageXmlValidator.ParsedMessage parsed =
                RemoteMessageXmlValidator.parseMessageXml(xml, maxMessageBytes);
        return decode(parsed, engine);
    }

    public static Message decode(final RemoteMessageXmlValidator.ParsedMessage parsed, final Engine engine)
            throws RemoteSecurityException {
        if (parsed == null) {
            throw new RemoteSecurityException("Message payload is missing");
        }
        if (engine == null) {
            throw new RemoteSecurityException("No engine is available to resolve remote message objects");
        }
        final Message message = new Message(parsed.channel(), parsed.event(), parsed.source());
        for (final RemoteMessageXmlValidator.PropertyRef property : parsed.properties()) {
            final Class<? extends StoredObject> expectedClass =
                    RemoteMessageXmlValidator.expectedPropertyClass(parsed.channel(), parsed.event(),
                            property.key());
            final StoredObject value = engine.getStoredObjectByUuid(expectedClass, property.uuid());
            if (value == null || !expectedClass.isInstance(value)) {
                throw new RemoteSecurityException("Remote message object is not available");
            }
            message.setObject(property.key(), value);
        }
        return message;
    }
}
