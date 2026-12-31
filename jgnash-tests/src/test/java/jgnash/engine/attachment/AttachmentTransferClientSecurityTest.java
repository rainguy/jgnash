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
package jgnash.engine.attachment;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import jgnash.engine.remote.RemoteCapability;
import jgnash.engine.remote.RemoteChannel;
import jgnash.engine.remote.RemoteClientDelegate;
import jgnash.engine.remote.RemoteFrame;
import jgnash.engine.remote.RemoteOpcodes;
import jgnash.engine.remote.RemoteSecurityException;
import jgnash.engine.remote.RemoteSession;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AttachmentTransferClientSecurityTest {

    @TempDir
    Path tempDir;

    @Test
    void boundedFrameBacklogPausesReadsAndReportsOverload() throws Exception {
        final AttachmentTransferClient client = new AttachmentTransferClient(tempDir);
        final RemoteClientDelegate delegate = delegate(client);
        final ThreadPoolExecutor serial = serial(client);
        final CountDownLatch blocking = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        serial.execute(() -> {
            blocking.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(blocking.await(5, TimeUnit.SECONDS));

        final FakeSession session = new FakeSession();
        delegate.onConnected(session);
        final RemoteFrame frame = new RemoteFrame('S', RemoteChannel.ATTACHMENT, session.getSessionId(), 1L,
                RemoteOpcodes.ATTACH_DELETE_DONE, new byte[0]);
        for (int i = 0; i < 64; i++) {
            delegate.onFrame(session, frame);
        }
        assertTrue(session.pauseCalls.get() >= 1, "a full pending-frame backlog must pause reads");
        assertEquals(0, session.overloads.get());

        delegate.onFrame(session, frame);
        assertEquals(1, session.overloads.get(), "a rejected frame must report overload");
        assertTrue(session.overloadReason.get() != null
                && session.overloadReason.get().contains("full"));
        final AtomicInteger pendingFrames = queuedFrames(client);
        assertEquals(64, pendingFrames.get());

        delegate.onClosed(session);
        release.countDown();
        awaitCondition(() -> pendingFrames.get() == 0, 5_000L);
        assertEquals(0, session.resumeCalls.get(),
                "a terminated client must not resume reads while draining discarded frames");
        client.disconnectFromServer();
    }

    @Test
    void onClosedCompletesFuturesAndCleansResourcesOffBlockedStateMonitor() throws Exception {
        final AttachmentTransferClient client = new AttachmentTransferClient(tempDir);
        final RemoteClientDelegate delegate = delegate(client);
        final FakeSession session = new FakeSession();
        delegate.onConnected(session);

        final Path temp = tempDir.resolve(".download-stalled.tmp");
        Files.writeString(temp, "partial");
        final FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE);
        final CompletableFuture<Path> future = new CompletableFuture<>();
        final Object state = downloadState("req-stalled", "stalled.bin", future, temp, channel);
        downloads(client).put("req-stalled", state);

        final CountDownLatch monitorHeld = new CountDownLatch(1);
        final CountDownLatch releaseMonitor = new CountDownLatch(1);
        final Thread locker = new Thread(() -> {
            synchronized (state) {
                monitorHeld.countDown();
                try {
                    releaseMonitor.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "attachment-client-state-monitor");
        locker.start();
        assertTrue(monitorHeld.await(5, TimeUnit.SECONDS));

        final long start = System.nanoTime();
        delegate.onClosed(session);
        final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMillis < 1_000L,
                "onClosed must not block on a state monitor held by disk I/O, took " + elapsedMillis + "ms");
        assertTrue(future.isDone() && future.isCompletedExceptionally(),
                "download future must fail immediately on close");
        assertTrue(downloads(client).isEmpty());
        assertTrue(Files.exists(temp), "stalled resource cleanup must wait for the state monitor");

        releaseMonitor.countDown();
        locker.join(5_000L);
        awaitCondition(() -> !Files.exists(temp), 5_000L);
        assertFalse(channel.isOpen(), "download cleanup must close the channel");
        client.disconnectFromServer();
    }

    private static RemoteClientDelegate delegate(final AttachmentTransferClient client) throws Exception {
        final Class<?> type = Class.forName(AttachmentTransferClient.class.getName()
                + "$AttachmentClientDelegate");
        final Constructor<?> constructor = type.getDeclaredConstructor(AttachmentTransferClient.class);
        constructor.setAccessible(true);
        return (RemoteClientDelegate) constructor.newInstance(client);
    }

    private static ThreadPoolExecutor serial(final AttachmentTransferClient client) throws Exception {
        final Field field = AttachmentTransferClient.class.getDeclaredField("serial");
        field.setAccessible(true);
        return (ThreadPoolExecutor) field.get(client);
    }

    private static AtomicInteger queuedFrames(final AttachmentTransferClient client) throws Exception {
        final Field field = AttachmentTransferClient.class.getDeclaredField("queuedFrames");
        field.setAccessible(true);
        return (AtomicInteger) field.get(client);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> downloads(final AttachmentTransferClient client) throws Exception {
        final Field field = AttachmentTransferClient.class.getDeclaredField("downloads");
        field.setAccessible(true);
        return (Map<String, Object>) field.get(client);
    }

    private static Object downloadState(final String requestId, final String name,
                                        final CompletableFuture<Path> future, final Path temp,
                                        final FileChannel channel) throws Exception {
        final Class<?> type = Class.forName(AttachmentTransferClient.class.getName() + "$DownloadState");
        final Constructor<?> constructor = type.getDeclaredConstructor(
                String.class, String.class, CompletableFuture.class);
        constructor.setAccessible(true);
        final Object state = constructor.newInstance(requestId, name, future);
        setField(state, "tempPath", temp);
        setField(state, "channel", channel);
        setField(state, "expectedSize", 7L);
        setField(state, "received", 7L);
        return state;
    }

    private static void setField(final Object target, final String name, final Object value) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void awaitCondition(final BooleanSupplier condition, final long timeoutMillis)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean());
    }

    private static final class FakeSession implements RemoteSession {
        private final AtomicInteger pauseCalls = new AtomicInteger();
        private final AtomicInteger resumeCalls = new AtomicInteger();
        private final AtomicInteger overloads = new AtomicInteger();
        private final AtomicReference<String> overloadReason = new AtomicReference<>();

        @Override
        public String getSessionId() {
            return "attachment-client-test";
        }

        @Override
        public String getPrincipal() {
            return "ATTACHMENT_CLIENT";
        }

        @Override
        public Set<RemoteCapability> getCapabilities() {
            return Set.of(RemoteCapability.ATTACHMENT);
        }

        @Override
        public X509Certificate getPeerCertificate() {
            return null;
        }

        @Override
        public RemoteChannel getChannel() {
            return RemoteChannel.ATTACHMENT;
        }

        @Override
        public String getRemoteAddress() {
            return "127.0.0.1";
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void send(final String opcode, final byte[] payload) throws RemoteSecurityException {
            // no-op
        }

        @Override
        public void requireCapability(final RemoteCapability capability) {
            // pre-authorized
        }

        @Override
        public void failProtocol(final String reason) {
            // no-op
        }

        @Override
        public void failOverload(final String reason) {
            overloads.incrementAndGet();
            overloadReason.set(reason);
        }

        @Override
        public void close() {
            // no-op
        }

        @Override
        public void setReadsPaused(final boolean paused) {
            if (paused) {
                pauseCalls.incrementAndGet();
            } else {
                resumeCalls.incrementAndGet();
            }
        }
    }
}
