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

import java.nio.file.Path;
import java.util.Objects;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

/**
 * Runtime remote security context shared by the remote channels of one endpoint.
 */
public final class RemoteSecurityContext {

    private static volatile RemoteSecurityConfig applicationClientConfig;

    private final RemoteSecurityConfig config;
    private final RemoteLimits limits;
    private final SSLContext sslContext;
    private final RemoteAuthorizationPolicy policy;

    private RemoteSecurityContext(final RemoteSecurityConfig config) throws RemoteSecurityException {
        this.config = Objects.requireNonNull(config, "config");
        this.limits = config.limits();
        this.sslContext = RemoteTlsSupport.createSslContext(config);
        if (config.role() == RemoteSecurityConfig.Role.SERVER) {
            this.policy = RemoteAuthorizationPolicy.load(config.policyPath());
        } else {
            this.policy = null;
        }
    }

    public static RemoteSecurityContext server(final RemoteSecurityConfig config) throws RemoteSecurityException {
        if (config == null || config.role() != RemoteSecurityConfig.Role.SERVER) {
            throw new RemoteSecurityException("Server remote security context requires a server configuration");
        }
        return new RemoteSecurityContext(config);
    }

    public static RemoteSecurityContext client(final RemoteSecurityConfig config) throws RemoteSecurityException {
        if (config == null || config.role() != RemoteSecurityConfig.Role.CLIENT) {
            throw new RemoteSecurityException("Client remote security context requires a client configuration");
        }
        return new RemoteSecurityContext(config);
    }

    public RemoteSecurityConfig.Role role() {
        return config.role();
    }

    public RemoteLimits limits() {
        return limits;
    }

    public RemoteAuthorizationPolicy policy() {
        if (policy == null) {
            throw new IllegalStateException("Client security context has no authorization policy");
        }
        return policy;
    }

    public SSLEngine newServerEngine() {
        return RemoteTlsSupport.newServerEngine(sslContext);
    }

    public SSLEngine newClientEngine(final String host, final int port) {
        return RemoteTlsSupport.newClientEngine(sslContext, host, port);
    }

    SSLContext sslContext() {
        return sslContext;
    }

    public static void setApplicationClientConfig(final RemoteSecurityConfig config) throws RemoteSecurityException {
        if (config == null || config.role() != RemoteSecurityConfig.Role.CLIENT) {
            throw new RemoteSecurityException("Application remote security configuration must be a client configuration");
        }
        applicationClientConfig = config;
    }

    public static RemoteSecurityConfig getApplicationClientConfig() {
        return applicationClientConfig;
    }

    /**
     * Returns a client security context from the application configuration, loading the
     * default client configuration file if one has not been set explicitly.
     *
     * @return configured client security context
     * @throws RemoteSecurityException if no complete client security configuration is available
     */
    public static RemoteSecurityContext loadApplicationClientContext() throws RemoteSecurityException {
        RemoteSecurityConfig config = applicationClientConfig;
        if (config == null) {
            final java.util.Optional<Path> defaultPath = RemoteSecurityConfigLoader.defaultClientConfigPath();
            if (defaultPath.isEmpty()) {
                throw new RemoteSecurityException("Remote connections require a client security configuration: "
                        + "pass --remoteSecurity <file> or create ~/.jgnash/remote-client.properties");
            }
            config = RemoteSecurityConfigLoader.loadClient(defaultPath.get());
            setApplicationClientConfig(config);
        }
        if (config.role() != RemoteSecurityConfig.Role.CLIENT) {
            throw new RemoteSecurityException("Application remote security configuration must be a client configuration");
        }
        return client(config);
    }

    public static void clearApplicationClientConfig() {
        applicationClientConfig = null;
    }

    public static Path applicationClientConfigPath() {
        return RemoteSecurityConfigLoader.defaultClientConfigPath().orElse(null);
    }
}
