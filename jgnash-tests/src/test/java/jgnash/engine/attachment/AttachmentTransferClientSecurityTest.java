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

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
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
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @Test
    void disconnectDuringStalledDownloadFinalizerCancelsWithoutPublishingCacheFile() throws Exception {
        final AttachmentTransferClient client = new AttachmentTransferClient(tempDir);
        final RemoteClientDelegate delegate = delegate(client);
        final FakeSession session = new FakeSession();
        delegate.onConnected(session);

        final Path temp = tempDir.resolve(".download-stalled.tmp");
        Files.writeString(temp, "content");
        final StallingFileChannel channel = new StallingFileChannel(
                FileChannel.open(temp, StandardOpenOption.WRITE));
        final CompletableFuture<Path> future = new CompletableFuture<>();
        final Object state = downloadState("req-stalled", "published.bin", future, temp, channel);
        downloads(client).put("req-stalled", state);

        final AtomicReference<Throwable> handlerFailure = new AtomicReference<>();
        final Thread handler = new Thread(() -> {
            try {
                invokeHandleDownloadEnd(client, "req-stalled");
            } catch (final Throwable t) {
                handlerFailure.set(t);
            }
        }, "attachment-client-stalled-finalizer");
        handler.start();
        assertTrue(channel.forceEntered.await(5, TimeUnit.SECONDS),
                "download finalizer must reach the forced flush while holding the state monitor");

        final long start = System.nanoTime();
        delegate.onClosed(session);
        final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(elapsedMillis < 1_000L,
                "disconnect must fail the download without waiting for the stalled finalizer");
        assertTrue(future.isDone() && future.isCompletedExceptionally(),
                "download future must fail immediately on disconnect");
        assertTrue(downloads(client).isEmpty(),
                "a cancelled download must leave the active download map");

        channel.releaseForce.countDown();
        handler.join(5_000L);
        assertFalse(handler.isAlive(), "stalled finalizer must finish once the flush is released");
        assertNull(handlerFailure.get());

        awaitCondition(() -> !Files.exists(temp), 5_000L);
        assertFalse(channel.isOpen(), "cancelled download cleanup must close the temp channel");
        assertFalse(Files.exists(tempDir.resolve("published.bin")),
                "a download reported as failed must never publish a cache file");
        client.disconnectFromServer();
    }

    @Test
    void expiredDeadlineCancelsStalledFinalizerWithoutDisconnectOrPublication() throws Exception {
        final AttachmentTransferClient client = new AttachmentTransferClient(tempDir);
        final RemoteClientDelegate delegate = delegate(client);
        final FakeSession session = new FakeSession();
        delegate.onConnected(session);

        final Path temp = tempDir.resolve(".download-deadline.tmp");
        Files.writeString(temp, "content");
        final StallingFileChannel channel = new StallingFileChannel(
                FileChannel.open(temp, StandardOpenOption.WRITE));
        final CompletableFuture<Path> future = new CompletableFuture<>();
        final Object state = downloadState("req-deadline", "timed-out.bin", future, temp, channel);
        downloads(client).put("req-deadline", state);

        final AtomicReference<Throwable> handlerFailure = new AtomicReference<>();
        final Thread handler = new Thread(() -> {
            try {
                invokeHandleDownloadEnd(client, "req-deadline");
            } catch (final Throwable t) {
                handlerFailure.set(t);
            }
        }, "attachment-client-deadline-finalizer");
        handler.start();
        assertTrue(channel.forceEntered.await(5, TimeUnit.SECONDS),
                "download finalizer must reach the forced flush while holding the state monitor");

        final ScheduledExecutorService scheduler = scheduler(client);
        scheduler.schedule(() -> {
            try {
                invokeFailDownload(client, state, new IOException("Attachment download timeout"));
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        }, 100L, TimeUnit.MILLISECONDS);

        awaitCondition(future::isDone, 5_000L);
        assertTrue(future.isCompletedExceptionally(),
                "an expired deadline must fail an OPEN download without waiting for the stalled finalizer");
        assertTrue(downloads(client).isEmpty(),
                "a deadline-cancelled download must leave the active download map");

        channel.releaseForce.countDown();
        handler.join(5_000L);
        assertFalse(handler.isAlive(), "stalled finalizer must finish once the flush is released");
        assertNull(handlerFailure.get());

        awaitCondition(() -> !Files.exists(temp), 5_000L);
        assertFalse(channel.isOpen(), "deadline-cancelled download cleanup must close the temp channel");
        assertFalse(Files.exists(tempDir.resolve("timed-out.bin")),
                "a deadline-cancelled download must not publish a cache file after the finalizer resumes");
        assertTrue(session.isOpen(), "deadline cancellation must not require a disconnect");
        client.disconnectFromServer();
    }

    @Test
    void callerCancellationOfStalledFinalizerCancelsWithoutPublishingCacheFile() throws Exception {
        final AttachmentTransferClient client = new AttachmentTransferClient(tempDir);
        final Path temp = tempDir.resolve(".download-caller-cancel.tmp");
        Files.writeString(temp, "content");
        final StallingFileChannel channel = new StallingFileChannel(
                FileChannel.open(temp, StandardOpenOption.WRITE));
        final Object state = downloadState("req-caller-cancel", "caller-cancelled.bin",
                new CompletableFuture<>(), temp, channel);
        final CompletableFuture<Path> future = bindDownloadFuture(client, state);
        downloads(client).put("req-caller-cancel", state);

        final AtomicReference<Throwable> handlerFailure = new AtomicReference<>();
        final Thread handler = new Thread(() -> {
            try {
                invokeHandleDownloadEnd(client, "req-caller-cancel");
            } catch (final Throwable t) {
                handlerFailure.set(t);
            }
        }, "attachment-client-caller-cancel-finalizer");
        handler.start();
        assertTrue(channel.forceEntered.await(5, TimeUnit.SECONDS),
                "download finalizer must reach the forced flush while holding the state monitor");

        assertTrue(future.cancel(true),
                "caller cancellation must win the lifecycle CAS while the finalizer is still OPEN");
        assertTrue(future.isCancelled());
        assertTrue(future.isDone() && future.isCompletedExceptionally());
        assertTrue(downloads(client).isEmpty(),
                "a caller-cancelled download must leave the active download map");

        channel.releaseForce.countDown();
        handler.join(5_000L);
        assertFalse(handler.isAlive(), "stalled finalizer must finish once the flush is released");
        assertNull(handlerFailure.get());

        awaitCondition(() -> !Files.exists(temp), 5_000L);
        assertFalse(channel.isOpen(), "caller-cancelled download cleanup must close the temp channel");
        assertFalse(Files.exists(tempDir.resolve("caller-cancelled.bin")),
                "caller-cancelled download must not publish a cache file after the finalizer resumes");
        client.disconnectFromServer();
    }

    @Test
    void callerCancellationIsRejectedOnceCommitWinsAndReportsMoveOutcome() throws Exception {
        final AttachmentTransferClient client = new AttachmentTransferClient(tempDir);
        final Path temp = tempDir.resolve(".download-committed.tmp");
        Files.writeString(temp, "content");
        final Object state = downloadState("req-committed", "committed.bin",
                new CompletableFuture<>(), temp, null);
        final CompletableFuture<Path> future = bindDownloadFuture(client, state);
        final AtomicInteger lifecycle = (AtomicInteger) getField(state, "lifecycle");
        lifecycle.set(1);
        final Path outcome = tempDir.resolve("committed.bin");

        assertFalse(future.cancel(true), "cancellation must be rejected once commit won");
        assertFalse(future.isCancelled(), "a committed download must not be marked cancelled");
        assertFalse(future.isDone());
        future.complete(outcome);
        assertEquals(outcome, future.get(1, TimeUnit.SECONDS),
                "caller must receive the move outcome after cancellation is rejected");
        client.disconnectFromServer();
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<Path> bindDownloadFuture(final AttachmentTransferClient client,
                                                               final Object state) throws Exception {
        final Class<?> futureType = Class.forName(AttachmentTransferClient.class.getName()
                + "$DownloadFuture");
        final Constructor<?> constructor = futureType.getDeclaredConstructor(
                AttachmentTransferClient.class);
        constructor.setAccessible(true);
        final CompletableFuture<Path> future = (CompletableFuture<Path>) constructor.newInstance(client);
        setField(state, "future", future);
        setField(future, "state", state);
        return future;
    }

    private static Object getField(final Object target, final String name) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void invokeHandleDownloadEnd(final AttachmentTransferClient client, final String requestId)
            throws Exception {
        final Method method = AttachmentTransferClient.class.getDeclaredMethod(
                "handleDownloadEnd", String.class);
        method.setAccessible(true);
        method.invoke(client, requestId);
    }

    private static void invokeFailDownload(final AttachmentTransferClient client, final Object state,
                                           final IOException error) throws Exception {
        final Method method = AttachmentTransferClient.class.getDeclaredMethod(
                "failDownload", state.getClass(), IOException.class);
        method.setAccessible(true);
        method.invoke(client, state, error);
    }

    private static ScheduledExecutorService scheduler(final AttachmentTransferClient client) throws Exception {
        final Field field = AttachmentTransferClient.class.getDeclaredField("scheduler");
        field.setAccessible(true);
        return (ScheduledExecutorService) field.get(client);
    }

    private static final class StallingFileChannel extends FileChannel {
        private final FileChannel delegate;
        private final CountDownLatch forceEntered = new CountDownLatch(1);
        private final CountDownLatch releaseForce = new CountDownLatch(1);

        private StallingFileChannel(final FileChannel delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read(final ByteBuffer dst) throws IOException {
            return delegate.read(dst);
        }

        @Override
        public long read(final ByteBuffer[] dsts, final int offset, final int length) throws IOException {
            return delegate.read(dsts, offset, length);
        }

        @Override
        public int write(final ByteBuffer src) throws IOException {
            return delegate.write(src);
        }

        @Override
        public long write(final ByteBuffer[] srcs, final int offset, final int length) throws IOException {
            return delegate.write(srcs, offset, length);
        }

        @Override
        public long position() throws IOException {
            return delegate.position();
        }

        @Override
        public FileChannel position(final long newPosition) throws IOException {
            delegate.position(newPosition);
            return this;
        }

        @Override
        public long size() throws IOException {
            return delegate.size();
        }

        @Override
        public FileChannel truncate(final long size) throws IOException {
            delegate.truncate(size);
            return this;
        }

        @Override
        public void force(final boolean metaData) throws IOException {
            forceEntered.countDown();
            try {
                if (!releaseForce.await(10, TimeUnit.SECONDS)) {
                    throw new IOException("Timed out waiting to release stalled forced flush");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while stalled in forced flush", e);
            }
            delegate.force(metaData);
        }

        @Override
        public long transferTo(final long position, final long count, final WritableByteChannel target)
                throws IOException {
            return delegate.transferTo(position, count, target);
        }

        @Override
        public long transferFrom(final ReadableByteChannel src, final long position, final long count)
                throws IOException {
            return delegate.transferFrom(src, position, count);
        }

        @Override
        public int read(final ByteBuffer dst, final long position) throws IOException {
            return delegate.read(dst, position);
        }

        @Override
        public int write(final ByteBuffer src, final long position) throws IOException {
            return delegate.write(src, position);
        }

        @Override
        public FileLock lock(final long position, final long size, final boolean shared) throws IOException {
            return delegate.lock(position, size, shared);
        }

        @Override
        public FileLock tryLock(final long position, final long size, final boolean shared) throws IOException {
            return delegate.tryLock(position, size, shared);
        }

        @Override
        public java.nio.MappedByteBuffer map(final MapMode mode, final long position, final long size)
                throws IOException {
            return delegate.map(mode, position, size);
        }

        @Override
        protected void implCloseChannel() throws IOException {
            delegate.close();
        }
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
