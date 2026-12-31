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

import java.util.Set;

import jgnash.engine.remote.RemoteMessageXmlValidator;
import jgnash.engine.remote.RemoteSecurityException;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RemoteMessagePolicyTest {

    private static final String VALID_XML = "<Message><channel>TRANSACTION</channel>"
            + "<event>TRANSACTION_ADD</event><MessageProperty>TRANSACTION</MessageProperty>"
            + "<MessageProperty>ACCOUNT</MessageProperty></Message>";

    @Test
    void allowsOnlyExplicitRemoteDataRefreshCombinations() {
        assertDoesNotThrow(() -> RemoteMessageXmlValidator.validateMessageXml(VALID_XML));
        assertDoesNotThrow(() -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.TRANSACTION, ChannelEvent.TRANSACTION_ADD,
                Set.of(MessageProperty.TRANSACTION, MessageProperty.ACCOUNT)));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.SYSTEM, ChannelEvent.FILE_CLOSING));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.SYSTEM, ChannelEvent.BACKGROUND_PROCESS_STARTED));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.ACCOUNT, ChannelEvent.TRANSACTION_ADD));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.ACCOUNT, ChannelEvent.ACCOUNT_ADD, Set.of(MessageProperty.CONFIG)));
    }

    @Test
    void rejectsLocalLifecycleEventsAndDisallowedPropertiesInXml() {
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>SYSTEM</channel><event>FILE_CLOSING</event></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>SYSTEM</channel><event>BACKGROUND_PROCESS_STARTED</event></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel><event>ACCOUNT_ADD</event>"
                        + "<MessageProperty>CONFIG</MessageProperty></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel><event>ACCOUNT_ADD</event>"
                        + "<MessageProperty>ACCOUNT</MessageProperty>"
                        + "<MessageProperty>CONFIG</MessageProperty></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel><event>ACCOUNT_ADD</event></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel></Message>"));
    }
}
