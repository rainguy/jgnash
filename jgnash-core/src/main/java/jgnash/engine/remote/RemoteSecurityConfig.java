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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable remote security configuration. Secrets are never included in {@link #toString()}.
 */
public final class RemoteSecurityConfig {

    public enum Role {
        SERVER,
        CLIENT
    }

    private final Role role;
    private final Path keyStorePath;
    private final char[] keyStorePassword;
    private final Path trustStorePath;
    private final char[] trustStorePassword;
    private final Path policyPath;
    private final RemoteLimits limits;

    private RemoteSecurityConfig(final Builder builder) {
        this.role = Objects.requireNonNull(builder.role, "role");
        this.keyStorePath = normalize(builder.keyStorePath, "keyStore");
        this.keyStorePassword = requirePassword(builder.keyStorePassword, "keyStorePassword");
        this.trustStorePath = normalize(builder.trustStorePath, "trustStore");
        this.trustStorePassword = requirePassword(builder.trustStorePassword, "trustStorePassword");
        this.policyPath = builder.policyPath == null ? null : normalize(builder.policyPath, "policy");
        this.limits = builder.limits == null ? RemoteLimits.defaults() : builder.limits;

        if (role == Role.SERVER && policyPath == null) {
            throw new IllegalArgumentException("Server remote security configuration requires an authorization policy");
        }
        if (role == Role.CLIENT && policyPath != null) {
            throw new IllegalArgumentException("Client remote security configuration must not specify an authorization policy");
        }

        validateReadableFile(keyStorePath, "keyStore");
        validateReadableFile(trustStorePath, "trustStore");
        if (policyPath != null) {
            validateReadableFile(policyPath, "policy");
        }
    }

    private static Path normalize(final Path path, final String name) {
        if (path == null) {
            throw new IllegalArgumentException(name + " path is required");
        }
        return path.toAbsolutePath().normalize();
    }

    private static char[] requirePassword(final char[] password, final String name) {
        if (password == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return password.clone();
    }

    private static void validateReadableFile(final Path path, final String name) {
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new IllegalArgumentException(name + " is not a readable regular file");
        }
    }

    public static Builder builder(final Role role) {
        return new Builder(role);
    }

    public Role role() {
        return role;
    }

    public Path keyStorePath() {
        return keyStorePath;
    }

    public char[] keyStorePassword() {
        return keyStorePassword.clone();
    }

    public Path trustStorePath() {
        return trustStorePath;
    }

    public char[] trustStorePassword() {
        return trustStorePassword.clone();
    }

    public Path policyPath() {
        return policyPath;
    }

    public RemoteLimits limits() {
        return limits;
    }

    @Override
    public String toString() {
        return "RemoteSecurityConfig{role=" + role
                + ", keyStore=" + keyStorePath
                + ", trustStore=" + trustStorePath
                + ", policy=" + policyPath
                + ", limits=" + limits + '}';
    }

    public static final class Builder {
        private final Role role;
        private Path keyStorePath;
        private char[] keyStorePassword;
        private Path trustStorePath;
        private char[] trustStorePassword;
        private Path policyPath;
        private RemoteLimits limits = RemoteLimits.defaults();

        private Builder(final Role role) {
            this.role = Objects.requireNonNull(role, "role");
        }

        public Builder keyStore(final Path path, final char[] password) {
            this.keyStorePath = path;
            this.keyStorePassword = password == null ? null : password.clone();
            return this;
        }

        public Builder trustStore(final Path path, final char[] password) {
            this.trustStorePath = path;
            this.trustStorePassword = password == null ? null : password.clone();
            return this;
        }

        public Builder policy(final Path path) {
            this.policyPath = path;
            return this;
        }

        public Builder limits(final RemoteLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        public RemoteSecurityConfig build() {
            try {
                return new RemoteSecurityConfig(this);
            } finally {
                if (keyStorePassword != null) {
                    Arrays.fill(keyStorePassword, '\0');
                }
                if (trustStorePassword != null) {
                    Arrays.fill(trustStorePassword, '\0');
                }
            }
        }
    }
}
