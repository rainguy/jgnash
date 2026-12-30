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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Explicit certificate-to-principal and capability authorization policy. Default deny.
 */
public final class RemoteAuthorizationPolicy {

    private static final Pattern PRINCIPAL_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern FINGERPRINT_PATTERN = Pattern.compile("[0-9a-fA-F]{64}");

    public record Entry(String principal, Set<RemoteCapability> capabilities) {
        public Entry {
            capabilities = Collections.unmodifiableSet(EnumSet.copyOf(capabilities));
        }
    }

    private final Map<String, Entry> entries;

    private RemoteAuthorizationPolicy(final Map<String, Entry> entries) {
        this.entries = Collections.unmodifiableMap(entries);
    }

    public static RemoteAuthorizationPolicy load(final Path path) throws RemoteSecurityException {
        if (path == null) {
            throw new RemoteSecurityException("Remote authorization policy path is required");
        }
        final Path policyFile = path.toAbsolutePath().normalize();
        if (!Files.isRegularFile(policyFile) || !Files.isReadable(policyFile)) {
            throw new RemoteSecurityException("Remote authorization policy is not readable");
        }

        final Map<String, Entry> entries = new HashMap<>();
        final Set<String> principals = new HashSet<>();

        final java.util.List<String> lines;
        try {
            lines = Files.readAllLines(policyFile, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new RemoteSecurityException("Unable to read remote authorization policy", e);
        }

        int lineNumber = 0;
        for (final String rawLine : lines) {
            lineNumber++;
            final String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            final String[] fields = line.split("\\s+");
            if (fields.length != 3) {
                throw new RemoteSecurityException("Malformed remote authorization policy line " + lineNumber);
            }
            final String fingerprintInput = fields[0];
            if (!FINGERPRINT_PATTERN.matcher(fingerprintInput).matches()) {
                throw new RemoteSecurityException("Invalid certificate fingerprint on policy line " + lineNumber);
            }
            final String fingerprint = fingerprintInput.toLowerCase(Locale.ROOT);
            final String principal = fields[1];
            if (!PRINCIPAL_PATTERN.matcher(principal).matches()) {
                throw new RemoteSecurityException("Invalid principal on policy line " + lineNumber);
            }
            final Set<RemoteCapability> capabilities = EnumSet.noneOf(RemoteCapability.class);
            final String[] capabilityFields = fields[2].split(",", -1);
            for (final String capability : capabilityFields) {
                if (capability.isEmpty()) {
                    throw new RemoteSecurityException("Empty capability on policy line " + lineNumber);
                }
                try {
                    capabilities.add(RemoteCapability.valueOf(capability));
                } catch (final IllegalArgumentException e) {
                    throw new RemoteSecurityException("Unknown capability on policy line " + lineNumber);
                }
            }
            if (capabilities.isEmpty()) {
                throw new RemoteSecurityException("Missing capabilities on policy line " + lineNumber);
            }
            if (entries.containsKey(fingerprint)) {
                throw new RemoteSecurityException("Duplicate certificate fingerprint on policy line " + lineNumber);
            }
            if (!principals.add(principal)) {
                throw new RemoteSecurityException("Duplicate principal on policy line " + lineNumber);
            }
            entries.put(fingerprint, new Entry(principal, capabilities));
        }

        return new RemoteAuthorizationPolicy(entries);
    }

    public static String fingerprint(final X509Certificate certificate) throws RemoteSecurityException {
        if (certificate == null) {
            throw new RemoteSecurityException("Peer certificate is unavailable");
        }
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            final StringBuilder builder = new StringBuilder(digest.length * 2);
            for (final byte value : digest) {
                builder.append(Character.forDigit((value >> 4) & 0xf, 16));
                builder.append(Character.forDigit(value & 0xf, 16));
            }
            return builder.toString();
        } catch (final NoSuchAlgorithmException | CertificateEncodingException e) {
            throw new RemoteSecurityException("Unable to calculate certificate fingerprint", e);
        }
    }

    public Entry authenticate(final X509Certificate certificate) throws RemoteSecurityException {
        final Entry entry = entries.get(fingerprint(certificate));
        if (entry == null) {
            throw new RemoteSecurityException("Peer certificate is not authorized by the remote policy");
        }
        return entry;
    }

    public Entry authorize(final X509Certificate certificate, final RemoteCapability capability)
            throws RemoteSecurityException {
        final Entry entry = authenticate(certificate);
        if (!entry.capabilities().contains(capability)) {
            throw new RemoteSecurityException("Peer certificate is not authorized for capability " + capability);
        }
        return entry;
    }

    public int size() {
        return entries.size();
    }
}
