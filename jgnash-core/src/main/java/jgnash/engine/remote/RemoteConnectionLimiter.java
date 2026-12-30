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

import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pre-TLS connection limits, bounded unauthenticated handshake quota, and bounded expiring
 * per-IP failed authentication/backoff state shared by every server channel.
 */
public final class RemoteConnectionLimiter {

    private static final int FAILED_AUTH_BLOCK_THRESHOLD = 8;
    private static final int MIN_TRACKED_FAILURES = 256;
    private static final int MAX_TRACKED_FAILURES = 4096;

    private final RemoteLimits limits;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<RemoteChannel, Integer> activePerChannel = new EnumMap<>(RemoteChannel.class);
    private final Map<String, Integer> activePerIp = new HashMap<>();
    private final LinkedHashMap<String, FailureState> failures = new LinkedHashMap<>();
    private final int maxTrackedFailures;
    private final long quietPeriodNanos;

    private int activeTotal;
    private int activeUnauthenticated;

    private static final class FailureState {
        int consecutiveFailures;
        long nextAllowedNanos;
        long blockedUntilNanos;
        long streakExpiresNanos;
        long lastDelayMillis;
    }

    public RemoteConnectionLimiter(final RemoteLimits limits) {
        this.limits = limits;
        this.maxTrackedFailures = Math.max(MIN_TRACKED_FAILURES,
                Math.min(MAX_TRACKED_FAILURES, limits.maxConnectionsTotal() * 8));
        final long quietMillis = Math.max(limits.failedAuthBackoffMaxMillis(),
                limits.failedAuthBlockDurationMillis());
        this.quietPeriodNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, quietMillis));
    }

    private static boolean isExpired(final FailureState state, final long now) {
        return state.streakExpiresNanos <= now;
    }

    public Reservation tryAcquire(final RemoteChannel channel, final String ip) {
        lock.lock();
        try {
            final long now = System.nanoTime();
            if (isBlockedLocked(ip, now)) {
                return null;
            }
            if (activeTotal >= limits.maxConnectionsTotal()
                    || activePerChannel.getOrDefault(channel, 0) >= limits.maxConnectionsPerChannel()
                    || activePerIp.getOrDefault(ip, 0) >= limits.maxConnectionsPerIp()
                    || activeUnauthenticated >= limits.maxUnauthenticatedHandshakes()) {
                return null;
            }
            activeTotal++;
            activeUnauthenticated++;
            activePerChannel.merge(channel, 1, Integer::sum);
            activePerIp.merge(ip, 1, Integer::sum);
            return new Reservation(this, channel, ip);
        } finally {
            lock.unlock();
        }
    }

    public boolean isBlocked(final String ip) {
        lock.lock();
        try {
            return isBlockedLocked(ip, System.nanoTime());
        } finally {
            lock.unlock();
        }
    }

    private boolean isBlockedLocked(final String ip, final long now) {
        final FailureState state = failures.get(ip);
        if (state == null) {
            return false;
        }
        if (isExpired(state, now)) {
            failures.remove(ip, state);
            return false;
        }
        return now < state.nextAllowedNanos || now < state.blockedUntilNanos;
    }

    public void recordFailure(final String ip) {
        lock.lock();
        try {
            final long now = System.nanoTime();
            FailureState state = failures.remove(ip);
            if (state != null && isExpired(state, now)) {
                state = null;
            }
            if (state == null) {
                state = new FailureState();
            }
            state.consecutiveFailures = Math.min(state.consecutiveFailures + 1, 31);
            final int shift = Math.min(state.consecutiveFailures - 1, 20);
            final long base = limits.failedAuthBackoffBaseMillis();
            final long max = limits.failedAuthBackoffMaxMillis();
            final long delayMillis = Math.min(max, base * (1L << shift));
            state.lastDelayMillis = delayMillis;
            state.nextAllowedNanos = Math.max(state.nextAllowedNanos,
                    now + TimeUnit.MILLISECONDS.toNanos(delayMillis));
            if (state.consecutiveFailures >= FAILED_AUTH_BLOCK_THRESHOLD) {
                state.blockedUntilNanos = Math.max(state.blockedUntilNanos,
                        now + TimeUnit.MILLISECONDS.toNanos(limits.failedAuthBlockDurationMillis()));
            }
            final long eligibilityEnd = Math.max(state.nextAllowedNanos, state.blockedUntilNanos);
            state.streakExpiresNanos = eligibilityEnd + quietPeriodNanos;
            failures.put(ip, state);
            if (failures.size() > maxTrackedFailures) {
                pruneFailuresLocked(now);
            }
        } finally {
            lock.unlock();
        }
    }

    private void pruneFailuresLocked(final long now) {
        final Iterator<Map.Entry<String, FailureState>> iterator = failures.entrySet().iterator();
        while (iterator.hasNext()) {
            if (isExpired(iterator.next().getValue(), now)) {
                iterator.remove();
            }
        }
        while (failures.size() > maxTrackedFailures) {
            final Iterator<Map.Entry<String, FailureState>> oldest = failures.entrySet().iterator();
            if (!oldest.hasNext()) {
                break;
            }
            oldest.next();
            oldest.remove();
        }
    }

    int trackedFailureCount() {
        lock.lock();
        try {
            return failures.size();
        } finally {
            lock.unlock();
        }
    }

    int maxTrackedFailureCount() {
        return maxTrackedFailures;
    }

    int consecutiveFailureCount(final String ip) {
        lock.lock();
        try {
            final FailureState state = failures.get(ip);
            return state == null || isExpired(state, System.nanoTime()) ? 0 : state.consecutiveFailures;
        } finally {
            lock.unlock();
        }
    }

    long lastBackoffMillis(final String ip) {
        lock.lock();
        try {
            final FailureState state = failures.get(ip);
            return state == null || isExpired(state, System.nanoTime()) ? 0L : state.lastDelayMillis;
        } finally {
            lock.unlock();
        }
    }

    public void recordSuccess(final String ip) {
        lock.lock();
        try {
            failures.remove(ip);
        } finally {
            lock.unlock();
        }
    }

    private void markAuthenticated(final Reservation reservation) {
        lock.lock();
        try {
            if (!reservation.released && !reservation.authenticated) {
                reservation.authenticated = true;
                activeUnauthenticated = Math.max(0, activeUnauthenticated - 1);
            }
        } finally {
            lock.unlock();
        }
    }

    private void release(final Reservation reservation) {
        lock.lock();
        try {
            if (reservation.released) {
                return;
            }
            reservation.released = true;
            activeTotal = Math.max(0, activeTotal - 1);
            if (!reservation.authenticated) {
                activeUnauthenticated = Math.max(0, activeUnauthenticated - 1);
            }
            decrement(activePerChannel, reservation.channel);
            decrement(activePerIp, reservation.ip);
        } finally {
            lock.unlock();
        }
    }

    private static <K> void decrement(final Map<K, Integer> map, final K key) {
        final Integer value = map.get(key);
        if (value == null || value <= 1) {
            map.remove(key);
        } else {
            map.put(key, value - 1);
        }
    }

    public int activeTotal() {
        lock.lock();
        try {
            return activeTotal;
        } finally {
            lock.unlock();
        }
    }

    public int activeUnauthenticated() {
        lock.lock();
        try {
            return activeUnauthenticated;
        } finally {
            lock.unlock();
        }
    }

    public static final class Reservation {
        private final RemoteConnectionLimiter limiter;
        private final RemoteChannel channel;
        private final String ip;
        private final AtomicBoolean authenticatedFlag = new AtomicBoolean(false);
        private boolean authenticated;
        private boolean released;

        private Reservation(final RemoteConnectionLimiter limiter, final RemoteChannel channel, final String ip) {
            this.limiter = limiter;
            this.channel = channel;
            this.ip = ip;
        }

        public void markAuthenticated() {
            if (authenticatedFlag.compareAndSet(false, true)) {
                limiter.markAuthenticated(this);
            }
        }

        public void release() {
            limiter.release(this);
        }
    }
}
