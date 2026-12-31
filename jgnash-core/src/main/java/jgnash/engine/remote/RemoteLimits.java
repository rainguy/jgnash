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

/**
 * Bounded operational limits for all remote security channels.
 */
public record RemoteLimits(
        int maxConnectionsTotal,
        int maxConnectionsPerChannel,
        int maxConnectionsPerIp,
        int maxUnauthenticatedHandshakes,
        int handshakeTimeoutMillis,
        int heartbeatIntervalMillis,
        int heartbeatTimeoutMillis,
        int maxFrameBytes,
        int maxMessageBytes,
        long maxAttachmentBytes,
        int maxAttachmentPathBytes,
        int maxConcurrentAttachmentTransfers,
        int attachmentTransferTimeoutMillis,
        int failedAuthBackoffBaseMillis,
        int failedAuthBackoffMaxMillis,
        int failedAuthBlockDurationMillis,
        int maxDatabaseAttemptBurst,
        int databaseAttemptRefillMillis,
        int maxDatabaseAttemptsInProgress,
        int databaseAttemptBackoffBaseMillis,
        int databaseAttemptBackoffMaxMillis,
        int maxLockPendingRequests,
        int maxLockWaitSeconds,
        int maxLockEntriesPerSession,
        int maxLockEntriesTotal,
        int maxLockOwnersPerSession,
        int maxLockOwnersTotal,
        int maxLockHoldsPerOwner) {

    public RemoteLimits {
        positive(maxConnectionsTotal, "maxConnectionsTotal");
        positive(maxConnectionsPerChannel, "maxConnectionsPerChannel");
        positive(maxConnectionsPerIp, "maxConnectionsPerIp");
        positive(maxUnauthenticatedHandshakes, "maxUnauthenticatedHandshakes");
        positive(handshakeTimeoutMillis, "handshakeTimeoutMillis");
        positive(heartbeatIntervalMillis, "heartbeatIntervalMillis");
        positive(heartbeatTimeoutMillis, "heartbeatTimeoutMillis");
        positive(maxFrameBytes, "maxFrameBytes");
        positive(maxMessageBytes, "maxMessageBytes");
        positive(maxAttachmentBytes, "maxAttachmentBytes");
        positive(maxAttachmentPathBytes, "maxAttachmentPathBytes");
        positive(maxConcurrentAttachmentTransfers, "maxConcurrentAttachmentTransfers");
        positive(attachmentTransferTimeoutMillis, "attachmentTransferTimeoutMillis");
        positive(failedAuthBackoffBaseMillis, "failedAuthBackoffBaseMillis");
        positive(failedAuthBackoffMaxMillis, "failedAuthBackoffMaxMillis");
        positive(failedAuthBlockDurationMillis, "failedAuthBlockDurationMillis");
        positive(maxDatabaseAttemptBurst, "maxDatabaseAttemptBurst");
        positive(databaseAttemptRefillMillis, "databaseAttemptRefillMillis");
        positive(maxDatabaseAttemptsInProgress, "maxDatabaseAttemptsInProgress");
        positive(databaseAttemptBackoffBaseMillis, "databaseAttemptBackoffBaseMillis");
        positive(databaseAttemptBackoffMaxMillis, "databaseAttemptBackoffMaxMillis");
        positive(maxLockPendingRequests, "maxLockPendingRequests");
        positive(maxLockWaitSeconds, "maxLockWaitSeconds");
        positive(maxLockEntriesPerSession, "maxLockEntriesPerSession");
        positive(maxLockEntriesTotal, "maxLockEntriesTotal");
        positive(maxLockOwnersPerSession, "maxLockOwnersPerSession");
        positive(maxLockOwnersTotal, "maxLockOwnersTotal");
        positive(maxLockHoldsPerOwner, "maxLockHoldsPerOwner");
        if (failedAuthBackoffMaxMillis < failedAuthBackoffBaseMillis) {
            throw new IllegalArgumentException("failedAuthBackoffMaxMillis must be >= base");
        }
        if (databaseAttemptBackoffMaxMillis < databaseAttemptBackoffBaseMillis) {
            throw new IllegalArgumentException("databaseAttemptBackoffMaxMillis must be >= base");
        }
        if (heartbeatTimeoutMillis < heartbeatIntervalMillis) {
            throw new IllegalArgumentException("heartbeatTimeoutMillis must be >= interval");
        }
        if (maxMessageBytes > maxFrameBytes) {
            throw new IllegalArgumentException("maxMessageBytes must be <= maxFrameBytes");
        }
    }

    private static void positive(final long value, final String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    public static RemoteLimits defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private int maxConnectionsTotal = 128;
        private int maxConnectionsPerChannel = 64;
        private int maxConnectionsPerIp = 64;
        private int maxUnauthenticatedHandshakes = 16;
        private int handshakeTimeoutMillis = 10_000;
        private int heartbeatIntervalMillis = 15_000;
        private int heartbeatTimeoutMillis = 45_000;
        private int maxFrameBytes = 65_536;
        private int maxMessageBytes = 32_768;
        private long maxAttachmentBytes = 64L * 1024L * 1024L;
        private int maxAttachmentPathBytes = 4096;
        private int maxConcurrentAttachmentTransfers = 4;
        private int attachmentTransferTimeoutMillis = 120_000;
        private int failedAuthBackoffBaseMillis = 250;
        private int failedAuthBackoffMaxMillis = 30_000;
        private int failedAuthBlockDurationMillis = 60_000;
        private int maxDatabaseAttemptBurst = 24;
        private int databaseAttemptRefillMillis = 1000;
        private int maxDatabaseAttemptsInProgress = 16;
        private int databaseAttemptBackoffBaseMillis = 500;
        private int databaseAttemptBackoffMaxMillis = 30_000;
        private int maxLockPendingRequests = 64;
        private int maxLockWaitSeconds = 90;
        private int maxLockEntriesPerSession = 256;
        private int maxLockEntriesTotal = 4096;
        private int maxLockOwnersPerSession = 256;
        private int maxLockOwnersTotal = 4096;
        private int maxLockHoldsPerOwner = 256;

        private Builder() {
        }

        public Builder maxConnectionsTotal(final int value) {
            this.maxConnectionsTotal = value;
            return this;
        }

        public Builder maxConnectionsPerChannel(final int value) {
            this.maxConnectionsPerChannel = value;
            return this;
        }

        public Builder maxConnectionsPerIp(final int value) {
            this.maxConnectionsPerIp = value;
            return this;
        }

        public Builder maxUnauthenticatedHandshakes(final int value) {
            this.maxUnauthenticatedHandshakes = value;
            return this;
        }

        public Builder handshakeTimeoutMillis(final int value) {
            this.handshakeTimeoutMillis = value;
            return this;
        }

        public Builder heartbeatIntervalMillis(final int value) {
            this.heartbeatIntervalMillis = value;
            return this;
        }

        public Builder heartbeatTimeoutMillis(final int value) {
            this.heartbeatTimeoutMillis = value;
            return this;
        }

        public Builder maxFrameBytes(final int value) {
            this.maxFrameBytes = value;
            return this;
        }

        public Builder maxMessageBytes(final int value) {
            this.maxMessageBytes = value;
            return this;
        }

        public Builder maxAttachmentBytes(final long value) {
            this.maxAttachmentBytes = value;
            return this;
        }

        public Builder maxAttachmentPathBytes(final int value) {
            this.maxAttachmentPathBytes = value;
            return this;
        }

        public Builder maxConcurrentAttachmentTransfers(final int value) {
            this.maxConcurrentAttachmentTransfers = value;
            return this;
        }

        public Builder attachmentTransferTimeoutMillis(final int value) {
            this.attachmentTransferTimeoutMillis = value;
            return this;
        }

        public Builder failedAuthBackoffBaseMillis(final int value) {
            this.failedAuthBackoffBaseMillis = value;
            return this;
        }

        public Builder failedAuthBackoffMaxMillis(final int value) {
            this.failedAuthBackoffMaxMillis = value;
            return this;
        }

        public Builder failedAuthBlockDurationMillis(final int value) {
            this.failedAuthBlockDurationMillis = value;
            return this;
        }

        public Builder maxDatabaseAttemptBurst(final int value) {
            this.maxDatabaseAttemptBurst = value;
            return this;
        }

        public Builder databaseAttemptRefillMillis(final int value) {
            this.databaseAttemptRefillMillis = value;
            return this;
        }

        public Builder maxDatabaseAttemptsInProgress(final int value) {
            this.maxDatabaseAttemptsInProgress = value;
            return this;
        }

        public Builder databaseAttemptBackoffBaseMillis(final int value) {
            this.databaseAttemptBackoffBaseMillis = value;
            return this;
        }

        public Builder databaseAttemptBackoffMaxMillis(final int value) {
            this.databaseAttemptBackoffMaxMillis = value;
            return this;
        }

        public Builder maxLockPendingRequests(final int value) {
            this.maxLockPendingRequests = value;
            return this;
        }

        public Builder maxLockWaitSeconds(final int value) {
            this.maxLockWaitSeconds = value;
            return this;
        }

        public Builder maxLockEntriesPerSession(final int value) {
            this.maxLockEntriesPerSession = value;
            return this;
        }

        public Builder maxLockEntriesTotal(final int value) {
            this.maxLockEntriesTotal = value;
            return this;
        }

        public Builder maxLockOwnersPerSession(final int value) {
            this.maxLockOwnersPerSession = value;
            return this;
        }

        public Builder maxLockOwnersTotal(final int value) {
            this.maxLockOwnersTotal = value;
            return this;
        }

        public Builder maxLockHoldsPerOwner(final int value) {
            this.maxLockHoldsPerOwner = value;
            return this;
        }

        public RemoteLimits build() {
            return new RemoteLimits(maxConnectionsTotal, maxConnectionsPerChannel, maxConnectionsPerIp,
                    maxUnauthenticatedHandshakes, handshakeTimeoutMillis, heartbeatIntervalMillis,
                    heartbeatTimeoutMillis, maxFrameBytes, maxMessageBytes, maxAttachmentBytes,
                    maxAttachmentPathBytes, maxConcurrentAttachmentTransfers, attachmentTransferTimeoutMillis,
                    failedAuthBackoffBaseMillis, failedAuthBackoffMaxMillis, failedAuthBlockDurationMillis,
                    maxDatabaseAttemptBurst, databaseAttemptRefillMillis, maxDatabaseAttemptsInProgress,
                    databaseAttemptBackoffBaseMillis, databaseAttemptBackoffMaxMillis,
                    maxLockPendingRequests, maxLockWaitSeconds, maxLockEntriesPerSession,
                    maxLockEntriesTotal, maxLockOwnersPerSession, maxLockOwnersTotal,
                    maxLockHoldsPerOwner);
        }
    }
}
