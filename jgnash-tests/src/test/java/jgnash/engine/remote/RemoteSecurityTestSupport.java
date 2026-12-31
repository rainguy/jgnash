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
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * Generates isolated TLS 1.3 test certificates, PKCS#12 stores, and authorization policies.
 */
public final class RemoteSecurityTestSupport {

    static {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    public static final String STORE_PASSWORD = "test-store-password";

    private static final AtomicInteger SERIAL = new AtomicInteger(1000);

    public record Identity(String name, X509Certificate certificate, Path keyStore) {
        public String fingerprint() {
            try {
                return RemoteAuthorizationPolicy.fingerprint(certificate);
            } catch (final RemoteSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public final Path directory;
    public final Identity ca;
    public final Identity server;
    public final Identity wrongHostServer;
    public final Identity untrustedServer;
    public final Identity expiredServer;
    public final Identity fullClient;
    public final Identity shutdownClient;
    public final Identity busOnlyClient;
    public final Identity dataOnlyClient;
    public final Identity lockOnlyClient;
    public final Identity attachmentOnlyClient;
    public final Identity unauthorizedClient;
    public final Identity wrongEkuClient;
    public final Identity expiredClient;
    public final Identity untrustedClient;
    public final Path serverTrustStore;
    public final Path clientTrustStore;
    public final Path emptyKeyStore;

    private RemoteSecurityTestSupport(final Path directory) throws Exception {
        this.directory = directory;
        Files.createDirectories(directory);

        final KeyPair caKeys = generateKeyPair();
        final X500Name caName = new X500Name("CN=jGnash Test CA");
        final X509Certificate caCert = certificate(caName, caKeys, caName, caKeys,
                new BasicConstraints(true), new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign),
                null, null, Instant.now().minus(1, ChronoUnit.DAYS), Instant.now().plus(365, ChronoUnit.DAYS));
        this.ca = new Identity("ca", caCert, null);

        final KeyPair rogueCaKeys = generateKeyPair();
        final X500Name rogueCaName = new X500Name("CN=jGnash Rogue CA");
        final X509Certificate rogueCaCert = certificate(rogueCaName, rogueCaKeys, rogueCaName, rogueCaKeys,
                new BasicConstraints(true), new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign),
                null, null, Instant.now().minus(1, ChronoUnit.DAYS), Instant.now().plus(365, ChronoUnit.DAYS));

        this.server = createIdentity("server", "CN=jGnash Server", caName, caKeys, caCert, true, false,
                false, false, "localhost");
        this.wrongHostServer = createIdentity("wrong-host-server", "CN=jGnash Wrong Host", caName, caKeys, caCert,
                true, false, false, false, "wrong-host.example");
        this.untrustedServer = createIdentity("untrusted-server", "CN=jGnash Untrusted Server", rogueCaName,
                rogueCaKeys, rogueCaCert, true, false, false, false, "localhost");
        this.expiredServer = createIdentity("expired-server", "CN=jGnash Expired Server", caName, caKeys, caCert,
                true, false, true, false, "localhost");
        this.fullClient = createIdentity("full-client", "CN=jGnash Full Client", caName, caKeys, caCert,
                false, false, false, false, null);
        this.shutdownClient = createIdentity("shutdown-client", "CN=jGnash Shutdown Client", caName, caKeys, caCert,
                false, false, false, false, null);
        this.busOnlyClient = createIdentity("bus-client", "CN=jGnash Bus Client", caName, caKeys, caCert,
                false, false, false, false, null);
        this.dataOnlyClient = createIdentity("data-client", "CN=jGnash Data Client", caName, caKeys, caCert,
                false, false, false, false, null);
        this.lockOnlyClient = createIdentity("lock-client", "CN=jGnash Lock Client", caName, caKeys, caCert,
                false, false, false, false, null);
        this.attachmentOnlyClient = createIdentity("attachment-client", "CN=jGnash Attachment Client", caName, caKeys,
                caCert, false, false, false, false, null);
        this.unauthorizedClient = createIdentity("unauthorized-client", "CN=jGnash Unknown Client", caName, caKeys,
                caCert, false, false, false, false, null);
        this.wrongEkuClient = createIdentity("wrong-eku-client", "CN=jGnash Wrong EKU Client", caName, caKeys,
                caCert, true, true, false, false, null);
        this.expiredClient = createIdentity("expired-client", "CN=jGnash Expired Client", caName, caKeys, caCert,
                false, false, true, false, null);
        this.untrustedClient = createIdentity("untrusted-client", "CN=jGnash Untrusted Client", rogueCaName,
                rogueCaKeys, rogueCaCert, false, false, false, false, null);

        this.serverTrustStore = writeTrustStore(directory.resolve("server-trust.p12"), List.of(caCert));
        this.clientTrustStore = writeTrustStore(directory.resolve("client-trust.p12"), List.of(caCert));
        this.emptyKeyStore = writeEmptyKeyStore(directory.resolve("empty-keys.p12"));
    }

    public static RemoteSecurityTestSupport create(final Path directory) throws Exception {
        return new RemoteSecurityTestSupport(directory);
    }

    public static int freePort() throws IOException {
        try (java.net.ServerSocket socket = new java.net.ServerSocket()) {
            socket.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            return socket.getLocalPort();
        }
    }

    private Identity createIdentity(final String name, final String subject, final X500Name issuerName,
                                    final KeyPair issuerKeys, final X509Certificate issuerCert,
                                    final boolean serverEku, final boolean wrongEku, final boolean expired,
                                    final boolean unused, final String sanHost) throws Exception {
        final KeyPair keys = generateKeyPair();
        final X500Name subjectName = new X500Name(subject);
        final Instant notBefore = expired ? Instant.now().minus(5, ChronoUnit.DAYS) : Instant.now().minus(1, ChronoUnit.DAYS);
        final Instant notAfter = expired ? Instant.now().minus(1, ChronoUnit.DAYS) : Instant.now().plus(365, ChronoUnit.DAYS);
        final KeyPurposeId keyPurpose = wrongEku
                ? KeyPurposeId.id_kp_serverAuth
                : (serverEku ? KeyPurposeId.id_kp_serverAuth : KeyPurposeId.id_kp_clientAuth);
        final GeneralNames subjectAlternativeNames = sanHost == null ? null
                : new GeneralNames(new GeneralName[]{
                new GeneralName(GeneralName.dNSName, sanHost),
                new GeneralName(GeneralName.iPAddress, "127.0.0.1")});
        final X509Certificate cert = certificate(subjectName, keys, issuerName, issuerKeys,
                new BasicConstraints(false), new KeyUsage(KeyUsage.digitalSignature),
                new ExtendedKeyUsage(keyPurpose), subjectAlternativeNames, notBefore, notAfter);
        final Path keyStore = writeKeyStore(directory.resolve(name + ".p12"), keys.getPrivate(), cert,
                issuerCert == null ? null : new X509Certificate[]{issuerCert});
        return new Identity(name, cert, keyStore);
    }

    private static KeyPair generateKeyPair() throws Exception {
        final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048, new SecureRandom());
        return generator.generateKeyPair();
    }

    private static X509Certificate certificate(final X500Name subject, final KeyPair subjectKeys,
                                               final X500Name issuer, final KeyPair issuerKeys,
                                               final BasicConstraints basicConstraints, final KeyUsage keyUsage,
                                               final ExtendedKeyUsage extendedKeyUsage,
                                               final GeneralNames subjectAlternativeNames,
                                               final Instant notBefore, final Instant notAfter) throws Exception {
        final JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                issuer, BigInteger.valueOf(SERIAL.incrementAndGet()),
                Date.from(notBefore), Date.from(notAfter), subject, subjectKeys.getPublic());
        builder.addExtension(Extension.basicConstraints, true, basicConstraints);
        builder.addExtension(Extension.keyUsage, true, keyUsage);
        if (extendedKeyUsage != null) {
            builder.addExtension(Extension.extendedKeyUsage, false, extendedKeyUsage);
        }
        if (subjectAlternativeNames != null) {
            builder.addExtension(Extension.subjectAlternativeName, false, subjectAlternativeNames);
        }
        final ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA")
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .build(issuerKeys.getPrivate());
        return new JcaX509CertificateConverter()
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .getCertificate(builder.build(signer));
    }

    private Path writeKeyStore(final Path path, final PrivateKey key, final X509Certificate cert,
                               final X509Certificate[] chain) throws Exception {
        final KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        final Certificate[] certificates;
        if (chain == null) {
            certificates = new Certificate[]{cert};
        } else {
            certificates = new Certificate[chain.length + 1];
            certificates[0] = cert;
            System.arraycopy(chain, 0, certificates, 1, chain.length);
        }
        keyStore.setKeyEntry("identity", key, STORE_PASSWORD.toCharArray(), certificates);
        try (final OutputStream outputStream = Files.newOutputStream(path)) {
            keyStore.store(outputStream, STORE_PASSWORD.toCharArray());
        }
        return path;
    }

    private Path writeTrustStore(final Path path, final List<X509Certificate> certificates) throws Exception {
        final KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        int index = 0;
        for (final X509Certificate certificate : certificates) {
            keyStore.setCertificateEntry("trusted-" + index++, certificate);
        }
        try (final OutputStream outputStream = Files.newOutputStream(path)) {
            keyStore.store(outputStream, STORE_PASSWORD.toCharArray());
        }
        return path;
    }

    private Path writeEmptyKeyStore(final Path path) throws Exception {
        final KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        try (final OutputStream outputStream = Files.newOutputStream(path)) {
            keyStore.store(outputStream, STORE_PASSWORD.toCharArray());
        }
        return path;
    }

    public Path policy(final String name, final Map<Identity, String> capabilities) throws IOException {
        final Path path = directory.resolve(name);
        final StringBuilder builder = new StringBuilder();
        builder.append("# test remote authorization policy\n");
        for (final Map.Entry<Identity, String> entry : capabilities.entrySet()) {
            builder.append(entry.getKey().fingerprint()).append(' ')
                    .append(entry.getKey().name().toUpperCase(Locale.ROOT).replace('-', '_')).append(' ')
                    .append(entry.getValue()).append('\n');
        }
        Files.writeString(path, builder.toString(), StandardCharsets.UTF_8);
        return path;
    }

    public Path defaultPolicy() throws IOException {
        return policy("remote-policy.txt", Map.of(
                fullClient, "DATA,BUS,LOCK,ATTACHMENT,SHUTDOWN",
                shutdownClient, "BUS,SHUTDOWN",
                busOnlyClient, "BUS",
                dataOnlyClient, "DATA",
                lockOnlyClient, "LOCK",
                attachmentOnlyClient, "ATTACHMENT",
                wrongEkuClient, "BUS",
                expiredClient, "BUS",
                untrustedClient, "BUS"));
    }

    public Path busPolicy() throws IOException {
        return policy("bus-policy.txt", Map.of(
                fullClient, "DATA,BUS,LOCK,ATTACHMENT,SHUTDOWN",
                shutdownClient, "BUS,SHUTDOWN",
                busOnlyClient, "BUS",
                dataOnlyClient, "DATA"));
    }

    public Path lockPolicy() throws IOException {
        return policy("lock-policy.txt", Map.of(
                fullClient, "DATA,BUS,LOCK,ATTACHMENT,SHUTDOWN",
                lockOnlyClient, "LOCK",
                busOnlyClient, "BUS"));
    }

    public Path attachmentPolicy() throws IOException {
        return policy("attachment-policy.txt", Map.of(
                fullClient, "DATA,BUS,LOCK,ATTACHMENT,SHUTDOWN",
                attachmentOnlyClient, "ATTACHMENT",
                dataOnlyClient, "DATA"));
    }

    public RemoteSecurityConfig serverConfig(final RemoteLimits limits, final Path policy) {
        return RemoteSecurityConfig.builder(RemoteSecurityConfig.Role.SERVER)
                .keyStore(server.keyStore(), STORE_PASSWORD.toCharArray())
                .trustStore(serverTrustStore, STORE_PASSWORD.toCharArray())
                .policy(policy)
                .limits(limits)
                .build();
    }

    public RemoteSecurityConfig serverConfig(final RemoteLimits limits, final Path policy, final Identity identity) {
        return RemoteSecurityConfig.builder(RemoteSecurityConfig.Role.SERVER)
                .keyStore(identity.keyStore(), STORE_PASSWORD.toCharArray())
                .trustStore(serverTrustStore, STORE_PASSWORD.toCharArray())
                .policy(policy)
                .limits(limits)
                .build();
    }

    public RemoteSecurityConfig clientConfig(final Identity identity, final RemoteLimits limits) {
        return clientConfig(identity, clientTrustStore, limits);
    }

    public RemoteSecurityConfig clientConfig(final Identity identity, final Path trustStore,
                                             final RemoteLimits limits) {
        return RemoteSecurityConfig.builder(RemoteSecurityConfig.Role.CLIENT)
                .keyStore(identity.keyStore(), STORE_PASSWORD.toCharArray())
                .trustStore(trustStore, STORE_PASSWORD.toCharArray())
                .limits(limits)
                .build();
    }

    public RemoteSecurityConfig clientConfigWithoutIdentity(final RemoteLimits limits) {
        return RemoteSecurityConfig.builder(RemoteSecurityConfig.Role.CLIENT)
                .keyStore(emptyKeyStore, STORE_PASSWORD.toCharArray())
                .trustStore(clientTrustStore, STORE_PASSWORD.toCharArray())
                .limits(limits)
                .build();
    }

    public SSLContext sslContext(final Identity identity, final Path trustStore, final String protocol)
            throws Exception {
        final KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (final InputStream inputStream = Files.newInputStream(identity.keyStore())) {
            keyStore.load(inputStream, STORE_PASSWORD.toCharArray());
        }
        final KeyManagerFactory keyManagerFactory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagerFactory.init(keyStore, STORE_PASSWORD.toCharArray());

        final KeyStore trust = KeyStore.getInstance("PKCS12");
        try (final InputStream inputStream = Files.newInputStream(trustStore)) {
            trust.load(inputStream, STORE_PASSWORD.toCharArray());
        }
        final TrustManagerFactory trustManagerFactory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagerFactory.init(trust);

        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagerFactory.getKeyManagers(), trustManagerFactory.getTrustManagers(), new SecureRandom());
        return context;
    }

    public static final class RawTlsClient implements AutoCloseable {

        private final SSLSocket socket;
        private final InputStream input;
        private final OutputStream output;
        private final StringBuilder pending = new StringBuilder();

        public RawTlsClient(final String host, final int port, final SSLContext context, final String protocol)
                throws Exception {
            this(host, port, context, protocol, 0);
        }

        public RawTlsClient(final String host, final int port, final SSLContext context, final String protocol,
                            final int receiveBufferSize) throws Exception {
            final Socket plain = new Socket();
            if (receiveBufferSize > 0) {
                plain.setReceiveBufferSize(receiveBufferSize);
            }
            plain.connect(new InetSocketAddress(host, port), 3000);
            plain.setSoTimeout(4000);
            socket = (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true);
            socket.setEnabledProtocols(new String[]{protocol});
            final SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(new String[]{protocol});
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            socket.setSoTimeout(4000);
            socket.startHandshake();
            input = socket.getInputStream();
            output = socket.getOutputStream();
        }

        public RawTlsClient(final String host, final int port, final SSLContext context) throws Exception {
            this(host, port, context, "TLSv1.3");
        }

        public void send(final String line) throws IOException {
            output.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
        }

        public void sendRaw(final byte[] bytes) throws IOException {
            output.write(bytes);
            output.flush();
        }

        public String readLine() throws IOException {
            while (true) {
                final int newline = pending.indexOf("\n");
                if (newline >= 0) {
                    String line = pending.substring(0, newline);
                    pending.delete(0, newline + 1);
                    if (line.endsWith("\r")) {
                        line = line.substring(0, line.length() - 1);
                    }
                    return line;
                }
                final int value = input.read();
                if (value < 0) {
                    return null;
                }
                pending.append((char) value);
                if (pending.length() > 1_000_000) {
                    throw new IOException("Line too long");
                }
            }
        }

        public boolean isClosedByPeer() {
            try {
                socket.setSoTimeout(1500);
                final int value = input.read();
                return value < 0;
            } catch (final java.net.SocketTimeoutException e) {
                return false;
            } catch (final IOException e) {
                return true;
            }
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (final IOException ignored) {
                // ignore
            }
        }
    }
}
