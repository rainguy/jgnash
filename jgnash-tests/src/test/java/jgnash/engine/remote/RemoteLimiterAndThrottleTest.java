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

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteLimiterAndThrottleTest {

    private static RemoteLimits connectionLimits() {
        return RemoteLimits.builder()
                .maxConnectionsTotal(4)
                .maxConnectionsPerChannel(2)
                .maxConnectionsPerIp(2)
                .maxUnauthenticatedHandshakes(3)
                .failedAuthBackoffBaseMillis(30)
                .failedAuthBackoffMaxMillis(60)
                .failedAuthBlockDurationMillis(250)
                .build();
    }

    @Test
    void connectionLimitsEnforceTotalChannelPerIpAndUnauthenticatedCaps() {
        final RemoteConnectionLimiter limiter = new RemoteConnectionLimiter(connectionLimits());

        final RemoteConnectionLimiter.Reservation bus1 =
                limiter.tryAcquire(RemoteChannel.BUS, "10.0.0.1");
        final RemoteConnectionLimiter.Reservation bus2 =
                limiter.tryAcquire(RemoteChannel.BUS, "10.0.0.1");
        assertNotNull(bus1);
        assertNotNull(bus2);
        assertEquals(2, limiter.activeTotal());
        assertEquals(2, limiter.activeUnauthenticated());

        // Per-channel and per-IP caps reject a third connection from the same IP/channel
        assertNull(limiter.tryAcquire(RemoteChannel.BUS, "10.0.0.1"));
        assertNull(limiter.tryAcquire(RemoteChannel.LOCK, "10.0.0.1"));

        final RemoteConnectionLimiter.Reservation lock1 =
                limiter.tryAcquire(RemoteChannel.LOCK, "10.0.0.2");
        assertNotNull(lock1);
        assertEquals(3, limiter.activeUnauthenticated());

        // Unauthenticated handshake quota rejects a fourth pending handshake
        assertNull(limiter.tryAcquire(RemoteChannel.LOCK, "10.0.0.3"));

        // Completing authentication releases only the unauthenticated quota, not the connection slot
        bus1.markAuthenticated();
        bus1.markAuthenticated();
        assertEquals(2, limiter.activeUnauthenticated());

        final RemoteConnectionLimiter.Reservation lock2 =
                limiter.tryAcquire(RemoteChannel.LOCK, "10.0.0.3");
        assertNotNull(lock2);
        assertEquals(4, limiter.activeTotal());

        // Total connection cap rejects any additional connection
        assertNull(limiter.tryAcquire(RemoteChannel.DATA, "10.0.0.4"));

        // Release the authenticated BUS connections; LOCK channel is now at its per-channel cap
        bus2.markAuthenticated();
        bus1.release();
        bus1.release();
        bus2.release();
        assertEquals(2, limiter.activeTotal());
        assertNull(limiter.tryAcquire(RemoteChannel.LOCK, "10.0.0.4"));

        // A connection on a channel with free capacity succeeds
        final RemoteConnectionLimiter.Reservation data =
                limiter.tryAcquire(RemoteChannel.DATA, "10.0.0.4");
        assertNotNull(data);
        assertEquals(3, limiter.activeTotal());

        data.release();
        lock1.release();
        lock2.release();
        assertEquals(0, limiter.activeTotal());
        assertEquals(0, limiter.activeUnauthenticated());
    }

    @Test
    void preAdmissionRefusalDoesNotRecordAuthenticationFailure() {
        final RemoteConnectionLimiter limiter = new RemoteConnectionLimiter(connectionLimits());
        final RemotePreTlsGuard guard = new RemotePreTlsGuard(limiter, RemoteChannel.BUS, 1000);
        guard.recordFailure();
        assertFalse(limiter.isBlocked(guard.ip()), "refusal without an admitted reservation must not backoff");
    }

    @Test
    void failedAuthenticationBackoffAndBlockAreAppliedPerIp() throws Exception {
        final RemoteConnectionLimiter limiter = new RemoteConnectionLimiter(connectionLimits());

        limiter.recordFailure("10.0.0.9");
        assertTrue(limiter.isBlocked("10.0.0.9"));
        assertFalse(limiter.isBlocked("10.0.0.10"));
        assertNotNull(limiter.tryAcquire(RemoteChannel.BUS, "10.0.0.10"));

        Thread.sleep(90L);
        assertFalse(limiter.isBlocked("10.0.0.9"));

        limiter.recordSuccess("10.0.0.9");
        assertFalse(limiter.isBlocked("10.0.0.9"));

        for (int i = 0; i < 8; i++) {
            limiter.recordFailure("10.0.0.9");
        }
        assertTrue(limiter.isBlocked("10.0.0.9"));
        assertNull(limiter.tryAcquire(RemoteChannel.BUS, "10.0.0.9"));
        assertFalse(limiter.isBlocked("10.0.0.11"));

        Thread.sleep(320L);
        assertFalse(limiter.isBlocked("10.0.0.9"));
        final RemoteConnectionLimiter.Reservation reservation =
                limiter.tryAcquire(RemoteChannel.BUS, "10.0.0.9");
        assertNotNull(reservation);
        reservation.release();
    }

    @Test
    void expiredFailureTrackingIsRemovedAndBounded() throws Exception {
        final RemoteConnectionLimiter limiter = new RemoteConnectionLimiter(connectionLimits());

        limiter.recordFailure("10.0.0.30");
        assertTrue(limiter.isBlocked("10.0.0.30"));
        assertEquals(1, limiter.trackedFailureCount());
        Thread.sleep(350L);
        assertFalse(limiter.isBlocked("10.0.0.30"));
        assertEquals(0, limiter.trackedFailureCount(), "quiet-period expired failure state must be released");

        for (int i = 0; i < 8; i++) {
            limiter.recordFailure("10.0.0.31");
        }
        assertTrue(limiter.isBlocked("10.0.0.31"));
        Thread.sleep(650L);
        assertFalse(limiter.isBlocked("10.0.0.31"));
        assertEquals(0, limiter.trackedFailureCount(), "expired block state must be released");

        final RemoteLimits boundedLimits = RemoteLimits.builder()
                .maxConnectionsTotal(4)
                .failedAuthBackoffBaseMillis(5000)
                .failedAuthBackoffMaxMillis(5000)
                .failedAuthBlockDurationMillis(5000)
                .build();
        final RemoteConnectionLimiter bounded = new RemoteConnectionLimiter(boundedLimits);
        final int attempts = bounded.maxTrackedFailureCount() + 64;
        String newest = null;
        for (int i = 0; i < attempts; i++) {
            newest = "10.1." + (i / 250) + "." + (i % 250);
            bounded.recordFailure(newest);
        }
        assertTrue(bounded.trackedFailureCount() <= bounded.maxTrackedFailureCount(),
                "failure tracking must remain bounded");
        assertTrue(bounded.isBlocked(newest), "recent active backoff must remain enforced");
        assertNull(bounded.tryAcquire(RemoteChannel.BUS, newest));
        assertNotNull(bounded.tryAcquire(RemoteChannel.BUS, "10.2.0.1"));
    }

    @Test
    void sequentialFailuresEscalateCooldownAcrossAdmittedRetriesAndResetAfterSuccessOrQuietPeriod() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxConnectionsTotal(4)
                .failedAuthBackoffBaseMillis(100)
                .failedAuthBackoffMaxMillis(400)
                .failedAuthBlockDurationMillis(500)
                .build();
        final RemoteConnectionLimiter limiter = new RemoteConnectionLimiter(limits);
        final String ip = "10.0.0.41";

        limiter.recordFailure(ip);
        assertEquals(1, limiter.consecutiveFailureCount(ip));
        assertEquals(100L, limiter.lastBackoffMillis(ip));

        awaitEligibleRetry(limiter, ip);
        limiter.recordFailure(ip);
        assertEquals(2, limiter.consecutiveFailureCount(ip));
        assertEquals(200L, limiter.lastBackoffMillis(ip), "admitted retry must escalate the cooldown");

        awaitEligibleRetry(limiter, ip);
        limiter.recordFailure(ip);
        assertEquals(3, limiter.consecutiveFailureCount(ip));
        assertEquals(400L, limiter.lastBackoffMillis(ip), "sequential failures must keep doubling");

        awaitEligibleRetry(limiter, ip);
        limiter.recordFailure(ip);
        assertEquals(4, limiter.consecutiveFailureCount(ip));
        assertEquals(400L, limiter.lastBackoffMillis(ip), "backoff must cap at failedAuthBackoffMaxMillis");

        limiter.recordSuccess(ip);
        assertEquals(0, limiter.consecutiveFailureCount(ip));
        assertEquals(0, limiter.trackedFailureCount());
        limiter.recordFailure(ip);
        assertEquals(1, limiter.consecutiveFailureCount(ip));
        assertEquals(100L, limiter.lastBackoffMillis(ip), "success must reset backoff escalation");

        Thread.sleep(750L);
        assertFalse(limiter.isBlocked(ip));
        assertEquals(0, limiter.trackedFailureCount(), "quiet period must expire the failure streak");
        limiter.recordFailure(ip);
        assertEquals(1, limiter.consecutiveFailureCount(ip), "failure after quiet period must restart the streak");
        assertEquals(100L, limiter.lastBackoffMillis(ip), "failure after quiet period must use the base cooldown");
    }

    private static void awaitEligibleRetry(final RemoteConnectionLimiter limiter, final String ip) {
        await().pollInterval(5, TimeUnit.MILLISECONDS).atMost(3, TimeUnit.SECONDS)
                .until(() -> !limiter.isBlocked(ip));
        final RemoteConnectionLimiter.Reservation reservation = limiter.tryAcquire(RemoteChannel.BUS, ip);
        assertNotNull(reservation, "eligible address must be admitted for the retry");
        reservation.release();
    }

    @Test
    void cappedBackoffEqualToBlockDurationRetainsStreakAcrossAdmittedRetries() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxConnectionsTotal(4)
                .failedAuthBackoffBaseMillis(100)
                .failedAuthBackoffMaxMillis(200)
                .failedAuthBlockDurationMillis(200)
                .build();
        final RemoteConnectionLimiter limiter = new RemoteConnectionLimiter(limits);
        final String ip = "10.0.0.42";

        limiter.recordFailure(ip);
        assertEquals(1, limiter.consecutiveFailureCount(ip));
        assertEquals(100L, limiter.lastBackoffMillis(ip));

        for (int failures = 2; failures <= 8; failures++) {
            awaitEligibleRetry(limiter, ip);
            limiter.recordFailure(ip);
            assertEquals(failures, limiter.consecutiveFailureCount(ip),
                    "streak must survive eligibility when the cooldown cap equals the block duration");
            assertEquals(200L, limiter.lastBackoffMillis(ip), "capped cooldown must stay at the maximum");
        }
        assertTrue(limiter.isBlocked(ip),
                "sequential admitted failures must still reach the consecutive-failure block");
    }

    @Test
    void databaseThrottleEnforcesBurstAndRecoversAfterRefill() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxDatabaseAttemptBurst(2)
                .databaseAttemptRefillMillis(200)
                .maxDatabaseAttemptsInProgress(4)
                .databaseAttemptBackoffBaseMillis(50)
                .databaseAttemptBackoffMaxMillis(50)
                .build();
        final RemoteDatabaseAttemptThrottle throttle = new RemoteDatabaseAttemptThrottle(limits);

        final RemoteDatabaseAttemptThrottle.Permit first = throttle.tryAcquire("client-a", "10.0.0.1");
        final RemoteDatabaseAttemptThrottle.Permit second = throttle.tryAcquire("client-a", "10.0.0.1");
        assertNotNull(first);
        assertNotNull(second);
        assertNull(throttle.tryAcquire("client-a", "10.0.0.1"));

        // Another identity has its own token bucket
        final RemoteDatabaseAttemptThrottle.Permit other = throttle.tryAcquire("client-b", "10.0.0.1");
        assertNotNull(other);
        other.release();

        Thread.sleep(320L);
        final RemoteDatabaseAttemptThrottle.Permit refilled = throttle.tryAcquire("client-a", "10.0.0.1");
        assertNotNull(refilled);
        refilled.release();
        first.release();
        first.release();
        second.release();
    }

    @Test
    void databaseThrottleBoundsConcurrentAttemptsAndIsolatesIdentities() throws Exception {
        final RemoteLimits limits = RemoteLimits.builder()
                .maxDatabaseAttemptBurst(5)
                .databaseAttemptRefillMillis(1000)
                .maxDatabaseAttemptsInProgress(1)
                .databaseAttemptBackoffBaseMillis(40)
                .databaseAttemptBackoffMaxMillis(40)
                .build();
        final RemoteDatabaseAttemptThrottle throttle = new RemoteDatabaseAttemptThrottle(limits);

        final RemoteDatabaseAttemptThrottle.Permit first = throttle.tryAcquire("client-a", "10.0.0.1");
        assertNotNull(first);
        assertNull(throttle.tryAcquire("client-b", "10.0.0.2"));

        first.release();
        first.release();
        Thread.sleep(80L);
        final RemoteDatabaseAttemptThrottle.Permit second = throttle.tryAcquire("client-b", "10.0.0.2");
        assertNotNull(second);
        second.release();

        final RemoteDatabaseAttemptThrottle.Permit third = throttle.tryAcquire("client-a", "10.0.0.1");
        assertNotNull(third);
        third.release();
    }
}
