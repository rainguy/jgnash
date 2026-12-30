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
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * JDK JSSE TLS 1.3 support. Uses only the explicitly configured PKCS#12 stores.
 */
public final class RemoteTlsSupport {

    public static final String TLS_PROTOCOL = "TLSv1.3";
    private static final String SERVER_AUTH_OID = "1.3.6.1.5.5.7.3.1";
    private static final String CLIENT_AUTH_OID = "1.3.6.1.5.5.7.3.2";

    private RemoteTlsSupport() {
    }

    static SSLContext createSslContext(final RemoteSecurityConfig config) throws RemoteSecurityException {
        try {
            final KeyStore keyStore = loadPkcs12(config.keyStorePath(), config.keyStorePassword());
            final KeyManagerFactory keyManagerFactory =
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagerFactory.init(keyStore, config.keyStorePassword());

            final KeyStore trustStore = loadPkcs12(config.trustStorePath(), config.trustStorePassword());
            final TrustManagerFactory trustManagerFactory =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagerFactory.init(trustStore);

            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagerFactory.getKeyManagers(), trustManagerFactory.getTrustManagers(), new SecureRandom());
            return context;
        } catch (final GeneralSecurityException | IOException | IllegalArgumentException e) {
            throw new RemoteSecurityException("Unable to initialize remote TLS configuration", e);
        }
    }

    private static KeyStore loadPkcs12(final java.nio.file.Path path, final char[] password)
            throws GeneralSecurityException, IOException {
        final KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (final InputStream inputStream = Files.newInputStream(path)) {
            keyStore.load(inputStream, password);
        }
        return keyStore;
    }

    public static SSLEngine newServerEngine(final SSLContext context) {
        final SSLEngine engine = context.createSSLEngine();
        engine.setUseClientMode(false);
        engine.setEnabledProtocols(new String[]{TLS_PROTOCOL});
        engine.setNeedClientAuth(true);
        final SSLParameters parameters = engine.getSSLParameters();
        parameters.setProtocols(new String[]{TLS_PROTOCOL});
        parameters.setNeedClientAuth(true);
        engine.setSSLParameters(parameters);
        return engine;
    }

    public static SSLEngine newClientEngine(final SSLContext context, final String host, final int port) {
        final SSLEngine engine = context.createSSLEngine(host, port);
        engine.setUseClientMode(true);
        engine.setEnabledProtocols(new String[]{TLS_PROTOCOL});
        final SSLParameters parameters = engine.getSSLParameters();
        parameters.setProtocols(new String[]{TLS_PROTOCOL});
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        engine.setSSLParameters(parameters);
        return engine;
    }

    public static SSLSocket openClientSocket(final SSLContext context, final String host, final int port,
                                             final int connectTimeoutMillis, final int handshakeTimeoutMillis)
            throws IOException, RemoteSecurityException {
        final Socket plain = new Socket();
        SSLSocket sslSocket = null;
        try {
            plain.connect(new InetSocketAddress(host, port), connectTimeoutMillis);
            plain.setTcpNoDelay(true);
            plain.setKeepAlive(true);
            sslSocket = (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true);
            sslSocket.setEnabledProtocols(new String[]{TLS_PROTOCOL});
            final SSLParameters parameters = sslSocket.getSSLParameters();
            parameters.setProtocols(new String[]{TLS_PROTOCOL});
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            sslSocket.setSSLParameters(parameters);
            sslSocket.setSoTimeout(handshakeTimeoutMillis);
            sslSocket.startHandshake();

            final SSLSession session = sslSocket.getSession();
            if (!TLS_PROTOCOL.equals(session.getProtocol())) {
                throw new RemoteSecurityException("TLS 1.3 is required for remote connections");
            }
            final X509Certificate serverCertificate = extractPeerCertificate(session);
            validatePeerCertificate(serverCertificate, false, new Date());
            return sslSocket;
        } catch (final IOException | RemoteSecurityException | RuntimeException e) {
            if (sslSocket != null) {
                try {
                    sslSocket.close();
                } catch (final IOException ignored) {
                    // ignore
                }
            } else {
                try {
                    plain.close();
                } catch (final IOException ignored) {
                    // ignore
                }
            }
            throw e;
        }
    }

    public static X509Certificate extractPeerCertificate(final SSLSession session) throws RemoteSecurityException {
        if (session == null) {
            throw new RemoteSecurityException("Peer TLS session is unavailable");
        }
        try {
            final Certificate[] certificates = session.getPeerCertificates();
            if (certificates == null || certificates.length == 0 || !(certificates[0] instanceof X509Certificate)) {
                throw new RemoteSecurityException("Peer certificate chain is unavailable");
            }
            return (X509Certificate) certificates[0];
        } catch (final SSLPeerUnverifiedException e) {
            throw new RemoteSecurityException("Peer certificate is not verified", e);
        }
    }

    public static void validatePeerCertificate(final X509Certificate certificate, final boolean client,
                                               final Date now) throws RemoteSecurityException {
        if (certificate == null) {
            throw new RemoteSecurityException("Peer certificate is unavailable");
        }
        try {
            certificate.checkValidity(now);
        } catch (final GeneralSecurityException e) {
            throw new RemoteSecurityException("Peer certificate is expired or not yet valid", e);
        }
        if (certificate.getBasicConstraints() >= 0) {
            throw new RemoteSecurityException("Peer certificate must be an end-entity certificate, not a CA");
        }
        final boolean[] keyUsage = certificate.getKeyUsage();
        if (keyUsage == null || keyUsage.length == 0 || !keyUsage[0]) {
            throw new RemoteSecurityException("Peer certificate must allow digital signature usage");
        }
        final List<String> extendedKeyUsage;
        try {
            extendedKeyUsage = certificate.getExtendedKeyUsage();
        } catch (final java.security.cert.CertificateParsingException e) {
            throw new RemoteSecurityException("Unable to parse peer certificate extended key usage", e);
        }
        if (extendedKeyUsage == null || extendedKeyUsage.isEmpty()) {
            throw new RemoteSecurityException("Peer certificate is missing extended key usage");
        }
        final String requiredOid = client ? CLIENT_AUTH_OID : SERVER_AUTH_OID;
        if (!extendedKeyUsage.contains(requiredOid)) {
            throw new RemoteSecurityException("Peer certificate has the wrong extended key usage");
        }
    }

    public static List<String> enabledProtocols() {
        return Collections.singletonList(TLS_PROTOCOL);
    }
}
