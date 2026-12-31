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

import java.util.Set;

import jgnash.engine.remote.RemoteMessageXmlValidator;
import jgnash.engine.remote.RemoteSecurityException;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RemoteMessagePolicyTest {

    private static final String SOURCE = "00000000-0000-0000-0000-000000000001";

    static String messageXml(final String channel, final String event, final String... properties) {
        final StringBuilder xml = new StringBuilder("<Message><channel>").append(channel)
                .append("</channel><event>").append(event)
                .append("</event><source>").append(SOURCE).append("</source><properties>");
        for (final String property : properties) {
            final String[] parts = property.split(":", 2);
            xml.append("<property key=\"").append(parts[0]).append("\" type=\"").append(parts[1])
                    .append("\" uuid=\"00000000-0000-0000-0000-000000000002\"/>");
        }
        xml.append("</properties></Message>");
        return xml.toString();
    }

    private static final String VALID_XML = messageXml("TRANSACTION", "TRANSACTION_ADD",
            "TRANSACTION:Transaction", "ACCOUNT:Account");

    @Test
    void allowsOnlyExplicitRemoteDataRefreshCombinations() {
        assertDoesNotThrow(() -> RemoteMessageXmlValidator.validateMessageXml(VALID_XML));
        assertDoesNotThrow(() -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.TRANSACTION, ChannelEvent.TRANSACTION_ADD,
                Set.of(MessageProperty.TRANSACTION, MessageProperty.ACCOUNT)));
        assertDoesNotThrow(() -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.BUDGET, ChannelEvent.BUDGET_GOAL_UPDATE,
                Set.of(MessageProperty.BUDGET, MessageProperty.ACCOUNT)));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.SYSTEM, ChannelEvent.FILE_CLOSING));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.SYSTEM, ChannelEvent.BACKGROUND_PROCESS_STARTED));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.ACCOUNT, ChannelEvent.TRANSACTION_ADD));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.ACCOUNT, ChannelEvent.ACCOUNT_ADD, Set.of(MessageProperty.CONFIG)));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateRemoteMessage(
                MessageChannel.TRANSACTION, ChannelEvent.TRANSACTION_ADD,
                Set.of(MessageProperty.TRANSACTION)));
    }

    @Test
    void rejectsLocalLifecycleEventsAndDisallowedPropertiesInXml() {
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("SYSTEM", "FILE_CLOSING")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("SYSTEM", "BACKGROUND_PROCESS_STARTED")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("ACCOUNT", "ACCOUNT_ADD", "CONFIG:Config")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("ACCOUNT", "ACCOUNT_ADD", "ACCOUNT:Account", "CONFIG:Config")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("ACCOUNT", "ACCOUNT_ADD")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel></Message>"));
    }

    @Test
    void budgetGoalUpdateRequiresBudgetAndAccountTypes() {
        assertDoesNotThrow(() -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("BUDGET", "BUDGET_GOAL_UPDATE", "BUDGET:Budget", "ACCOUNT:Account")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("BUDGET", "BUDGET_GOAL_UPDATE", "BUDGET:Budget")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("BUDGET", "BUDGET_GOAL_UPDATE", "BUDGET:Budget", "ACCOUNT:Budget")));
    }

    @Test
    void rejectsDuplicateDisorderedTypedAndExtraElements() {
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("ACCOUNT", "ACCOUNT_ADD", "ACCOUNT:Account", "ACCOUNT:Account")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("ACCOUNT", "ACCOUNT_ADD", "ACCOUNT:Config")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                messageXml("ACCOUNT", "ACCOUNT_ADD", "ACCOUNT:Account").replace(
                        "uuid=\"00000000-0000-0000-0000-000000000002\"", "uuid=\"not-a-uuid\"")));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><event>ACCOUNT_ADD</event><channel>ACCOUNT</channel>"
                        + "<source>" + SOURCE + "</source><properties><property key=\"ACCOUNT\" "
                        + "type=\"Account\" uuid=\"00000000-0000-0000-0000-000000000002\"/>"
                        + "</properties></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel><event>ACCOUNT_ADD</event><source>"
                        + SOURCE + "</source><properties><property key=\"ACCOUNT\" type=\"Account\" "
                        + "uuid=\"00000000-0000-0000-0000-000000000002\" extra=\"x\"/>"
                        + "</properties></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel><event>ACCOUNT_ADD</event><source>"
                        + SOURCE + "</source><properties><property key=\"ACCOUNT\" type=\"Account\" "
                        + "uuid=\"00000000-0000-0000-0000-000000000002\"/><extra/></properties></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel><event>ACCOUNT_ADD</event><source>"
                        + SOURCE + "</source><properties><property key=\"ACCOUNT\" type=\"Account\" "
                        + "uuid=\"00000000-0000-0000-0000-000000000002\">text</property>"
                        + "</properties></Message>"));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<Message><channel>ACCOUNT</channel><event>ACCOUNT_ADD</event><source>"
                        + "not-a-uuid</source><properties><property key=\"ACCOUNT\" type=\"Account\" "
                        + "uuid=\"00000000-0000-0000-0000-000000000002\"/></properties></Message>"));
    }

    @Test
    void rejectsOversizedAndDeeplyNestedDocuments() {
        final StringBuilder nested = new StringBuilder("<Message>");
        for (int i = 0; i < 16; i++) {
            nested.append("<x>");
        }
        for (int i = 0; i < 16; i++) {
            nested.append("</x>");
        }
        nested.append("</Message>");
        assertThrows(RemoteSecurityException.class,
                () -> RemoteMessageXmlValidator.parseMessageXml(nested.toString(), 4096));
        final StringBuilder huge = new StringBuilder(VALID_XML);
        while (huge.length() <= 4096) {
            huge.append(' ');
        }
        assertThrows(RemoteSecurityException.class,
                () -> RemoteMessageXmlValidator.parseMessageXml(huge.toString(), 4096));
        assertThrows(RemoteSecurityException.class, () -> RemoteMessageXmlValidator.validateMessageXml(
                "<!DOCTYPE Message [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><Message>&x;</Message>"));
    }
}
