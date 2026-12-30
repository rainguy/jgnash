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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Gateway-side database connection-attempt throttle independent of JDBC authentication outcome.
 * Uses a per-identity/IP token bucket, bounded concurrent attempts, and exponential rejection backoff.
 */
public final class RemoteDatabaseAttemptThrottle {

    private static final int MAX_TRACKED_KEYS = 4096;

    private final RemoteLimits limits;
    private final Map<String, Bucket> buckets = new LinkedHashMap<>(128, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, Bucket> eldest) {
            return size() > MAX_TRACKED_KEYS;
        }
    };
    private int inProgress;

    private static final class Bucket {
        double tokens;
        long lastRefillNanos;
        int rejectStreak;
        long nextAllowedNanos;
    }

    public RemoteDatabaseAttemptThrottle(final RemoteLimits limits) {
        this.limits = limits;
    }

    public synchronized Permit tryAcquire(final String identity, final String ip) {
        final long now = System.nanoTime();
        final String key = identity + "|" + ip;
        final Bucket bucket = buckets.computeIfAbsent(key, k -> {
            final Bucket created = new Bucket();
            created.tokens = limits.maxDatabaseAttemptBurst();
            created.lastRefillNanos = now;
            return created;
        });

        if (now < bucket.nextAllowedNanos) {
            return null;
        }
        refill(bucket, now);

        if (bucket.tokens < 1.0 || inProgress >= limits.maxDatabaseAttemptsInProgress()) {
            bucket.rejectStreak = Math.min(bucket.rejectStreak + 1, 30);
            final long base = limits.databaseAttemptBackoffBaseMillis();
            final long max = limits.databaseAttemptBackoffMaxMillis();
            final long delayMillis = Math.min(max, base * (1L << Math.min(bucket.rejectStreak - 1, 20)));
            bucket.nextAllowedNanos = Math.max(bucket.nextAllowedNanos,
                    now + TimeUnit.MILLISECONDS.toNanos(delayMillis));
            return null;
        }

        bucket.tokens -= 1.0;
        bucket.rejectStreak = 0;
        inProgress++;
        return new Permit();
    }

    private void refill(final Bucket bucket, final long now) {
        final long elapsed = now - bucket.lastRefillNanos;
        if (elapsed > 0) {
            final double refill = (double) elapsed
                    / TimeUnit.MILLISECONDS.toNanos(limits.databaseAttemptRefillMillis());
            bucket.tokens = Math.min(limits.maxDatabaseAttemptBurst(), bucket.tokens + refill);
            bucket.lastRefillNanos = now;
        }
    }

    private synchronized void release() {
        if (inProgress > 0) {
            inProgress--;
        }
    }

    public final class Permit {
        private final AtomicBoolean released = new AtomicBoolean(false);

        public void release() {
            if (released.compareAndSet(false, true)) {
                RemoteDatabaseAttemptThrottle.this.release();
            }
        }
    }
}
