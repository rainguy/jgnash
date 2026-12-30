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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;

import jgnash.engine.EngineException;
import jgnash.engine.jpa.JpaNetworkServer;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteSecurityConfigurationTest {

    private static RemoteSecurityTestSupport support;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void beforeAll() throws Exception {
        support = RemoteSecurityTestSupport.create(tempDir.resolve("security"));
    }

    @Test
    void policyDefaultsToDenyAndEnforcesExplicitCapabilities() throws Exception {
        final Path policyFile = support.busPolicy();
        final RemoteAuthorizationPolicy policy = RemoteAuthorizationPolicy.load(policyFile);

        final RemoteAuthorizationPolicy.Entry entry = policy.authorize(support.busOnlyClient.certificate(),
                RemoteCapability.BUS);
        assertEquals("BUS_CLIENT", entry.principal());
        assertThrows(RemoteSecurityException.class,
                () -> policy.authorize(support.busOnlyClient.certificate(), RemoteCapability.SHUTDOWN));
        assertThrows(RemoteSecurityException.class,
                () -> policy.authorize(support.unauthorizedClient.certificate(), RemoteCapability.BUS));
        assertThrows(RemoteSecurityException.class,
                () -> policy.authorize(support.lockOnlyClient.certificate(), RemoteCapability.LOCK));
    }

    @Test
    void malformedPolicyEntriesFailClosed() throws Exception {
        final String fingerprint = support.fullClient.fingerprint();

        final Path malformed = tempDir.resolve("malformed-policy.txt");
        Files.writeString(malformed, "not-a-fingerprint principal BUS\n", StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteAuthorizationPolicy.load(malformed));

        final Path duplicateFingerprint = tempDir.resolve("duplicate-fingerprint-policy.txt");
        Files.writeString(duplicateFingerprint, fingerprint + " one BUS\n" + fingerprint + " two BUS\n",
                StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteAuthorizationPolicy.load(duplicateFingerprint));

        final Path duplicatePrincipal = tempDir.resolve("duplicate-principal-policy.txt");
        Files.writeString(duplicatePrincipal, fingerprint + " same BUS\n"
                + support.busOnlyClient.fingerprint() + " same BUS\n", StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteAuthorizationPolicy.load(duplicatePrincipal));

        final Path unknownCapability = tempDir.resolve("unknown-capability-policy.txt");
        Files.writeString(unknownCapability, fingerprint + " one ADMIN\n", StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteAuthorizationPolicy.load(unknownCapability));

        final Path emptyCapability = tempDir.resolve("empty-capability-policy.txt");
        Files.writeString(emptyCapability, fingerprint + " one BUS,\n", StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteAuthorizationPolicy.load(emptyCapability));
    }

    @Test
    void remoteSecurityConfigRedactsPasswordsAndRequiresCompleteStores() throws Exception {
        final RemoteLimits limits = RemoteLimits.defaults();
        final RemoteSecurityConfig serverConfig = support.serverConfig(limits, support.defaultPolicy());
        assertNotNull(serverConfig.policyPath());
        assertFalse(serverConfig.toString().contains(RemoteSecurityTestSupport.STORE_PASSWORD));

        assertThrows(IllegalArgumentException.class,
                () -> RemoteSecurityConfig.builder(RemoteSecurityConfig.Role.SERVER)
                        .keyStore(support.server.keyStore(), RemoteSecurityTestSupport.STORE_PASSWORD.toCharArray())
                        .trustStore(support.serverTrustStore, RemoteSecurityTestSupport.STORE_PASSWORD.toCharArray())
                        .build());
        assertThrows(IllegalArgumentException.class,
                () -> RemoteSecurityConfig.builder(RemoteSecurityConfig.Role.CLIENT)
                        .keyStore(support.fullClient.keyStore(), RemoteSecurityTestSupport.STORE_PASSWORD.toCharArray())
                        .trustStore(support.clientTrustStore, RemoteSecurityTestSupport.STORE_PASSWORD.toCharArray())
                        .policy(support.defaultPolicy())
                        .build());
        assertThrows(IllegalArgumentException.class,
                () -> RemoteSecurityConfig.builder(RemoteSecurityConfig.Role.CLIENT)
                        .trustStore(support.clientTrustStore, RemoteSecurityTestSupport.STORE_PASSWORD.toCharArray())
                        .build());
    }

    @Test
    void loaderRejectsUnknownDuplicateAndPolicyOnClientConfiguration() throws Exception {
        final Path valid = tempDir.resolve("valid-client.properties");
        Files.writeString(valid, "role=client\n"
                + "keyStore=" + support.fullClient.keyStore() + "\n"
                + "keyStorePassword=" + RemoteSecurityTestSupport.STORE_PASSWORD + "\n"
                + "trustStore=" + support.clientTrustStore + "\n"
                + "trustStorePassword=" + RemoteSecurityTestSupport.STORE_PASSWORD + "\n"
                + "limits.maxConnectionsTotal=12\n", StandardCharsets.UTF_8);
        final RemoteSecurityConfig loaded = RemoteSecurityConfigLoader.loadClient(valid);
        assertEquals(RemoteSecurityConfig.Role.CLIENT, loaded.role());
        assertEquals(12, loaded.limits().maxConnectionsTotal());
        assertArrayEquals(RemoteSecurityTestSupport.STORE_PASSWORD.toCharArray(),
                loaded.keyStorePassword());

        final Path unknownKey = tempDir.resolve("unknown-key.properties");
        Files.writeString(unknownKey, "role=client\nbogus=value\n", StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteSecurityConfigLoader.loadClient(unknownKey));

        final Path duplicateKey = tempDir.resolve("duplicate-key.properties");
        Files.writeString(duplicateKey, "role=client\nrole=client\n", StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteSecurityConfigLoader.loadClient(duplicateKey));

        final Path clientWithPolicy = tempDir.resolve("client-with-policy.properties");
        Files.writeString(clientWithPolicy, "role=client\n"
                + "keyStore=" + support.fullClient.keyStore() + "\n"
                + "keyStorePassword=" + RemoteSecurityTestSupport.STORE_PASSWORD + "\n"
                + "trustStore=" + support.clientTrustStore + "\n"
                + "trustStorePassword=" + RemoteSecurityTestSupport.STORE_PASSWORD + "\n"
                + "policy=" + support.defaultPolicy() + "\n", StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteSecurityConfigLoader.loadClient(clientWithPolicy));

        final Path serverWithoutPolicy = tempDir.resolve("server-without-policy.properties");
        Files.writeString(serverWithoutPolicy, "role=server\n"
                + "keyStore=" + support.server.keyStore() + "\n"
                + "keyStorePassword=" + RemoteSecurityTestSupport.STORE_PASSWORD + "\n"
                + "trustStore=" + support.serverTrustStore + "\n"
                + "trustStorePassword=" + RemoteSecurityTestSupport.STORE_PASSWORD + "\n", StandardCharsets.UTF_8);
        assertThrows(RemoteSecurityException.class, () -> RemoteSecurityConfigLoader.loadServer(serverWithoutPolicy));

        assertThrows(RemoteSecurityException.class, () -> RemoteSecurityConfigLoader.load(valid,
                RemoteSecurityConfig.Role.SERVER));
    }

    @Test
    void securityContextRequiresMatchingRoleAndValidPolicy() throws Exception {
        final RemoteLimits limits = RemoteLimits.defaults();
        final RemoteSecurityConfig serverConfig = support.serverConfig(limits, support.defaultPolicy());
        final RemoteSecurityConfig clientConfig = support.clientConfig(support.fullClient, limits);

        assertThrows(RemoteSecurityException.class, () -> RemoteSecurityContext.server(clientConfig));
        assertThrows(RemoteSecurityException.class, () -> RemoteSecurityContext.client(serverConfig));

        final RemoteSecurityContext server = RemoteSecurityContext.server(serverConfig);
        assertEquals(RemoteSecurityConfig.Role.SERVER, server.role());
        assertNotNull(server.policy());
        assertThrows(IllegalStateException.class,
                () -> RemoteSecurityContext.client(clientConfig).policy());
    }

    @Test
    void peerCertificateValidationRejectsExpiredCaWrongEkuAndMissingUsage() throws Exception {
        final Date now = new Date();

        RemoteTlsSupport.validatePeerCertificate(support.fullClient.certificate(), true, now);
        RemoteTlsSupport.validatePeerCertificate(support.server.certificate(), false, now);

        assertThrows(RemoteSecurityException.class,
                () -> RemoteTlsSupport.validatePeerCertificate(support.expiredClient.certificate(), true, now));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteTlsSupport.validatePeerCertificate(support.ca.certificate(), true, now));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteTlsSupport.validatePeerCertificate(support.wrongEkuClient.certificate(), true, now));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteTlsSupport.validatePeerCertificate(support.fullClient.certificate(), false, now));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteTlsSupport.validatePeerCertificate(null, true, now));
    }

    @Test
    void limitsRejectInvalidBounds() {
        assertThrows(IllegalArgumentException.class,
                () -> RemoteLimits.builder().maxFrameBytes(100).maxMessageBytes(200).build());
        assertThrows(IllegalArgumentException.class,
                () -> RemoteLimits.builder().heartbeatIntervalMillis(1000).heartbeatTimeoutMillis(500).build());
        assertThrows(IllegalArgumentException.class,
                () -> RemoteLimits.builder().failedAuthBackoffBaseMillis(1000)
                        .failedAuthBackoffMaxMillis(500).build());
        assertThrows(IllegalArgumentException.class,
                () -> RemoteLimits.builder().maxConnectionsTotal(0).build());
    }

    @Test
    void protocolFramesAndHandshakesRejectMalformedDowngradeAndOversizedInputs() throws Exception {
        final String sessionId = RemoteProtocol.newToken();
        final byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        final RemoteFrame frame = new RemoteFrame('C', RemoteChannel.BUS, sessionId, 1L,
                RemoteOpcodes.BUS_MESSAGE, payload);
        final String encoded = RemoteProtocol.encodeFrame(frame, 1024);
        final RemoteFrame decoded = RemoteProtocol.decodeFrame(encoded, 2048, 1024);
        assertEquals(frame.direction(), decoded.direction());
        assertEquals(frame.channel(), decoded.channel());
        assertEquals(frame.sessionId(), decoded.sessionId());
        assertEquals(frame.sequence(), decoded.sequence());
        assertEquals(frame.opcode(), decoded.opcode());
        assertArrayEquals(frame.payload(), decoded.payload());

        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.decodeFrame(encoded.replace("JGNASH-FRAME/1 ", "JGNASH-FRAME/2 "), 2048, 1024));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.decodeFrame("JGNASH-FRAME/1 C BUS " + sessionId + " 1 BUS_MESSAGE", 2048, 1024));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.decodeFrame("JGNASH-FRAME/1 S BUS " + sessionId + " 0 BUS_MESSAGE aGk=", 2048, 1024));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.decodeFrame("JGNASH-FRAME/1 X BUS " + sessionId + " 1 BUS_MESSAGE aGk=", 2048, 1024));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.decodeFrame("JGNASH-FRAME/1 C DATA " + sessionId + " 1 BUS_MESSAGE aGk=", 2048, 1024));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.decodeFrame("JGNASH-FRAME/1 C BUS short 1 BUS_MESSAGE aGk=", 2048, 1024));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.decodeFrame("JGNASH-FRAME/1 C BUS " + sessionId + " 1 BUS_MESSAGE !!!", 2048, 1024));
        final String huge = RemoteProtocol.encodeFrame(new RemoteFrame('C', RemoteChannel.BUS, sessionId, 1L,
                RemoteOpcodes.BUS_MESSAGE, new byte[2048]), 4096);
        assertThrows(RemoteSecurityException.class, () -> RemoteProtocol.decodeFrame(huge, 4096, 1024));

        final String nonce = RemoteProtocol.newToken();
        final String hello = RemoteProtocol.encodeHello(RemoteChannel.BUS, nonce);
        assertEquals(RemoteChannel.BUS, RemoteProtocol.parseHello(hello, RemoteChannel.BUS).channel());
        assertThrows(RemoteSecurityException.class, () -> RemoteProtocol.parseHello(hello, RemoteChannel.LOCK));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.parseHello("JGNASH-REMOTE/2 HELLO BUS " + nonce, RemoteChannel.BUS));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.parseHello("JGNASH-REMOTE/1 HELLO DATA " + nonce, RemoteChannel.DATA));

        final String welcome = RemoteProtocol.encodeWelcome(sessionId, nonce);
        assertEquals(sessionId, RemoteProtocol.parseWelcome(welcome).sessionId());
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.parseWelcome("JGNASH-REMOTE/1 WELCOME bad " + nonce));
        assertThrows(RemoteSecurityException.class,
                () -> RemoteProtocol.decodeUtf8(new byte[]{(byte) 0xff, (byte) 0xfe}, 10));
        RemoteProtocol.validateRequestId("req-1_ok");
        assertThrows(RemoteSecurityException.class, () -> RemoteProtocol.validateRequestId("../bad"));
    }

    @Test
    void serverRefusesToStartWithoutCompleteServerSecurityConfiguration() {
        final JpaNetworkServer server = new JpaNetworkServer();
        assertThrows(EngineException.class, () -> server.startServer("missing.h2", 5600,
                new char[0], (RemoteSecurityConfig) null));
        final RemoteSecurityConfig clientConfig = support.clientConfig(support.fullClient, RemoteLimits.defaults());
        assertThrows(EngineException.class, () -> server.startServer("missing.h2", 5600,
                new char[0], clientConfig));
    }
}
