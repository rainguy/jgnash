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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Strict loader for remote security configuration files.
 *
 * <p>Properties file format:
 * <pre>
 * role=server|client
 * keyStore=/path/identity.p12
 * keyStorePasswordEnv=JGNASH_KEYSTORE_PASSWORD
 * trustStore=/path/trust.p12
 * trustStorePasswordEnv=JGNASH_TRUSTSTORE_PASSWORD
 * policy=/path/remote-policy.txt   # server only
 * limits.maxConnectionsTotal=128   # optional limit overrides
 * </pre>
 *
 * Password sources are exactly one of {@code *Password}, {@code *PasswordEnv}, or
 * {@code *PasswordFile}. Direct password properties are intended for tests and
 * controlled deployments; environment or owner-readable password files are preferred.
 */
public final class RemoteSecurityConfigLoader {

    private static final String DEFAULT_CLIENT_PATH = ".jgnash/remote-client.properties";
    private static final String CLIENT_CONFIG_PROPERTY = "jgnash.remote.clientConfig";

    private RemoteSecurityConfigLoader() {
    }

    public static RemoteSecurityConfig loadServer(final Path file) throws RemoteSecurityException {
        return load(file, RemoteSecurityConfig.Role.SERVER);
    }

    public static RemoteSecurityConfig loadClient(final Path file) throws RemoteSecurityException {
        return load(file, RemoteSecurityConfig.Role.CLIENT);
    }

    public static Optional<Path> defaultClientConfigPath() {
        final String property = System.getProperty(CLIENT_CONFIG_PROPERTY);
        if (property != null && !property.isBlank()) {
            return Optional.of(Paths.get(property).toAbsolutePath().normalize());
        }
        final Path defaultPath = Paths.get(System.getProperty("user.home"), DEFAULT_CLIENT_PATH);
        if (Files.isRegularFile(defaultPath)) {
            return Optional.of(defaultPath.toAbsolutePath().normalize());
        }
        return Optional.empty();
    }

    public static RemoteSecurityConfig load(final Path file, final RemoteSecurityConfig.Role expectedRole)
            throws RemoteSecurityException {
        if (file == null) {
            throw new RemoteSecurityException("Remote security configuration file is required");
        }
        final Path configFile = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(configFile) || !Files.isReadable(configFile)) {
            throw new RemoteSecurityException("Remote security configuration file is not readable: " + configFile);
        }

        final Map<String, String> properties = parseProperties(configFile);
        final RemoteSecurityConfig.Role role;
        try {
            role = RemoteSecurityConfig.Role.valueOf(require(properties, "role").toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new RemoteSecurityException("Invalid remote security role");
        }
        if (role != expectedRole) {
            throw new RemoteSecurityException("Remote security configuration role mismatch");
        }

        final Path parent = configFile.getParent();
        final Path keyStore = resolvePath(parent, require(properties, "keyStore"), "keyStore");
        final Path trustStore = resolvePath(parent, require(properties, "trustStore"), "trustStore");
        final char[] keyStorePassword = resolvePassword(properties, parent, "keyStorePassword");
        final char[] trustStorePassword = resolvePassword(properties, parent, "trustStorePassword");

        Path policy = null;
        if (properties.containsKey("policy")) {
            if (role != RemoteSecurityConfig.Role.SERVER) {
                throw new RemoteSecurityException("Client configuration must not specify an authorization policy");
            }
            policy = resolvePath(parent, require(properties, "policy"), "policy");
        }
        if (role == RemoteSecurityConfig.Role.SERVER && policy == null) {
            throw new RemoteSecurityException("Server configuration requires a policy");
        }

        final RemoteLimits.Builder limitsBuilder = RemoteLimits.builder();
        for (final Map.Entry<String, String> entry : properties.entrySet()) {
            final String key = entry.getKey();
            if (key.startsWith("limits.")) {
                applyLimit(limitsBuilder, key.substring("limits.".length()), entry.getValue());
            }
        }

        try {
            final RemoteLimits limits = limitsBuilder.build();
            final RemoteSecurityConfig.Builder builder = RemoteSecurityConfig.builder(role)
                    .keyStore(keyStore, keyStorePassword)
                    .trustStore(trustStore, trustStorePassword)
                    .limits(limits);
            if (policy != null) {
                builder.policy(policy);
            }
            return builder.build();
        } catch (final IllegalArgumentException e) {
            throw new RemoteSecurityException("Invalid remote security configuration: " + e.getMessage(), e);
        } finally {
            java.util.Arrays.fill(keyStorePassword, '\0');
            java.util.Arrays.fill(trustStorePassword, '\0');
        }
    }

    private static Map<String, String> parseProperties(final Path file) throws RemoteSecurityException {
        final List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new RemoteSecurityException("Unable to read remote security configuration", e);
        }

        final Map<String, String> map = new LinkedHashMap<>();
        int lineNumber = 0;
        for (final String rawLine : lines) {
            lineNumber++;
            final String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            final int index = line.indexOf('=');
            if (index <= 0) {
                throw new RemoteSecurityException("Malformed remote security configuration line " + lineNumber);
            }
            final String key = line.substring(0, index).trim();
            final String value = line.substring(index + 1).trim();
            if (key.isEmpty() || value.isEmpty()) {
                throw new RemoteSecurityException("Malformed remote security configuration line " + lineNumber);
            }
            if (map.put(key, value) != null) {
                throw new RemoteSecurityException("Duplicate remote security configuration key: " + key);
            }
            if (!isKnownKey(key)) {
                throw new RemoteSecurityException("Unknown remote security configuration key: " + key);
            }
        }
        return map;
    }

    private static boolean isKnownKey(final String key) {
        return switch (key) {
            case "role", "keyStore", "trustStore", "policy",
                    "keyStorePassword", "keyStorePasswordEnv", "keyStorePasswordFile",
                    "trustStorePassword", "trustStorePasswordEnv", "trustStorePasswordFile" -> true;
            default -> key.startsWith("limits.") && isKnownLimitKey(key.substring("limits.".length()));
        };
    }

    private static boolean isKnownLimitKey(final String field) {
        return switch (field) {
            case "maxConnectionsTotal", "maxConnectionsPerChannel", "maxConnectionsPerIp",
                    "maxUnauthenticatedHandshakes", "handshakeTimeoutMillis", "heartbeatIntervalMillis",
                    "heartbeatTimeoutMillis", "maxFrameBytes", "maxMessageBytes", "maxAttachmentBytes",
                    "maxAttachmentPathBytes", "maxConcurrentAttachmentTransfers",
                    "attachmentTransferTimeoutMillis", "failedAuthBackoffBaseMillis",
                    "failedAuthBackoffMaxMillis", "failedAuthBlockDurationMillis",
                    "maxDatabaseAttemptBurst", "databaseAttemptRefillMillis",
                    "maxDatabaseAttemptsInProgress", "databaseAttemptBackoffBaseMillis",
                    "databaseAttemptBackoffMaxMillis", "maxLockPendingRequests", "maxLockWaitSeconds",
                    "maxLockEntriesPerSession", "maxLockEntriesTotal", "maxLockOwnersPerSession",
                    "maxLockOwnersTotal", "maxLockHoldsPerOwner" -> true;
            default -> false;
        };
    }

    private static void applyLimit(final RemoteLimits.Builder builder, final String field, final String value)
            throws RemoteSecurityException {
        try {
            switch (field) {
                case "maxConnectionsTotal" -> builder.maxConnectionsTotal(parseInt(value));
                case "maxConnectionsPerChannel" -> builder.maxConnectionsPerChannel(parseInt(value));
                case "maxConnectionsPerIp" -> builder.maxConnectionsPerIp(parseInt(value));
                case "maxUnauthenticatedHandshakes" -> builder.maxUnauthenticatedHandshakes(parseInt(value));
                case "handshakeTimeoutMillis" -> builder.handshakeTimeoutMillis(parseInt(value));
                case "heartbeatIntervalMillis" -> builder.heartbeatIntervalMillis(parseInt(value));
                case "heartbeatTimeoutMillis" -> builder.heartbeatTimeoutMillis(parseInt(value));
                case "maxFrameBytes" -> builder.maxFrameBytes(parseInt(value));
                case "maxMessageBytes" -> builder.maxMessageBytes(parseInt(value));
                case "maxAttachmentBytes" -> builder.maxAttachmentBytes(parseLong(value));
                case "maxAttachmentPathBytes" -> builder.maxAttachmentPathBytes(parseInt(value));
                case "maxConcurrentAttachmentTransfers" -> builder.maxConcurrentAttachmentTransfers(parseInt(value));
                case "attachmentTransferTimeoutMillis" -> builder.attachmentTransferTimeoutMillis(parseInt(value));
                case "failedAuthBackoffBaseMillis" -> builder.failedAuthBackoffBaseMillis(parseInt(value));
                case "failedAuthBackoffMaxMillis" -> builder.failedAuthBackoffMaxMillis(parseInt(value));
                case "failedAuthBlockDurationMillis" -> builder.failedAuthBlockDurationMillis(parseInt(value));
                case "maxDatabaseAttemptBurst" -> builder.maxDatabaseAttemptBurst(parseInt(value));
                case "databaseAttemptRefillMillis" -> builder.databaseAttemptRefillMillis(parseInt(value));
                case "maxDatabaseAttemptsInProgress" -> builder.maxDatabaseAttemptsInProgress(parseInt(value));
                case "databaseAttemptBackoffBaseMillis" -> builder.databaseAttemptBackoffBaseMillis(parseInt(value));
                case "databaseAttemptBackoffMaxMillis" -> builder.databaseAttemptBackoffMaxMillis(parseInt(value));
                case "maxLockPendingRequests" -> builder.maxLockPendingRequests(parseInt(value));
                case "maxLockWaitSeconds" -> builder.maxLockWaitSeconds(parseInt(value));
                case "maxLockEntriesPerSession" -> builder.maxLockEntriesPerSession(parseInt(value));
                case "maxLockEntriesTotal" -> builder.maxLockEntriesTotal(parseInt(value));
                case "maxLockOwnersPerSession" -> builder.maxLockOwnersPerSession(parseInt(value));
                case "maxLockOwnersTotal" -> builder.maxLockOwnersTotal(parseInt(value));
                case "maxLockHoldsPerOwner" -> builder.maxLockHoldsPerOwner(parseInt(value));
                default -> throw new RemoteSecurityException("Unknown limit property: limits." + field);
            }
        } catch (final NumberFormatException e) {
            throw new RemoteSecurityException("Invalid numeric limit: limits." + field);
        }
    }

    private static int parseInt(final String value) {
        return Integer.parseInt(value);
    }

    private static long parseLong(final String value) {
        return Long.parseLong(value);
    }

    private static String require(final Map<String, String> map, final String key) throws RemoteSecurityException {
        final String value = map.get(key);
        if (value == null || value.isBlank()) {
            throw new RemoteSecurityException("Missing remote security configuration key: " + key);
        }
        return value;
    }

    private static Path resolvePath(final Path parent, final String value, final String key)
            throws RemoteSecurityException {
        try {
            Path path = Paths.get(value);
            if (!path.isAbsolute() && parent != null) {
                path = parent.resolve(path);
            }
            return path.toAbsolutePath().normalize();
        } catch (final RuntimeException e) {
            throw new RemoteSecurityException("Invalid path for " + key, e);
        }
    }

    private static char[] resolvePassword(final Map<String, String> properties, final Path parent, final String base)
            throws RemoteSecurityException {
        final List<String> sources = new ArrayList<>();
        if (properties.containsKey(base)) {
            sources.add(base);
        }
        if (properties.containsKey(base + "Env")) {
            sources.add(base + "Env");
        }
        if (properties.containsKey(base + "File")) {
            sources.add(base + "File");
        }
        if (sources.size() != 1) {
            throw new RemoteSecurityException("Exactly one password source is required for " + base);
        }
        final String source = sources.get(0);
        if (source.equals(base)) {
            return properties.get(base).toCharArray();
        }
        if (source.equals(base + "Env")) {
            final String envName = properties.get(source);
            final String value = System.getenv(envName);
            if (value == null || value.isEmpty()) {
                throw new RemoteSecurityException("Environment variable for " + base + " is not set");
            }
            return value.toCharArray();
        }
        final Path passwordFile = resolvePath(parent, properties.get(source), source);
        if (!Files.isRegularFile(passwordFile) || !Files.isReadable(passwordFile)) {
            throw new RemoteSecurityException("Password file for " + base + " is not readable");
        }
        try {
            final byte[] bytes = Files.readAllBytes(passwordFile);
            if (bytes.length > 4096) {
                throw new RemoteSecurityException("Password file for " + base + " is too large");
            }
            int length = bytes.length;
            while (length > 0 && (bytes[length - 1] == '\n' || bytes[length - 1] == '\r')) {
                length--;
            }
            final String value = new String(bytes, 0, length, StandardCharsets.UTF_8);
            if (value.isEmpty()) {
                throw new RemoteSecurityException("Password file for " + base + " is empty");
            }
            return value.toCharArray();
        } catch (final IOException e) {
            throw new RemoteSecurityException("Unable to read password file for " + base, e);
        }
    }
}
