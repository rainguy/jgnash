/*
 * jGnash, a personal finance application
 * Copyright (C) 2001-2020 Craig Cavanaugh
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package jgnash.engine.remote;

import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LineBasedFrameDecoder;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NettyRemoteSessionFlowControlTest {

    private static final RemoteLimits LIMITS = RemoteLimits.defaults();

    @Test
    void timedOutQueuedWriteIsNeverSentAfterDeadline() throws Exception {
        try (ChannelFixture fixture = new ChannelFixture(false, false)) {
            final NettyRemoteSession session = fixture.session();
            final CountDownLatch blocked = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            fixture.context().executor().execute(() -> {
                blocked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(blocked.await(5, TimeUnit.SECONDS));

            final RemoteSession.FlowWriteResult result = session.sendFlowControlled("BUS_SHUTDOWN_ACK",
                    RemoteProtocol.payloadUtf8("OK"), 150L, () -> false);
            assertEquals(RemoteSession.FlowWriteResult.ABORTED, result,
                    "a write still queued at the deadline must be aborted");
            assertEquals(0, fixture.blocker().writes.get(),
                    "the cancelled queued write must not reach the transport");

            release.countDown();
            fixture.context().executor().submit(() -> {
            }).get(5, TimeUnit.SECONDS);
            assertEquals(0, fixture.blocker().writes.get(),
                    "the queued write must stay revoked when the event loop drains");
            assertEquals(0L, session.pendingOutboundBytes());
        }
    }

    @Test
    void submittedWriteHeldPastDeadlineClosesTransportAndNeverReportsLateSuccess() throws Exception {
        try (ChannelFixture fixture = new ChannelFixture(true, false)) {
            final NettyRemoteSession session = fixture.session();
            final RemoteSession.FlowWriteResult result = session.sendFlowControlled("BUS_SHUTDOWN_ACK",
                    RemoteProtocol.payloadUtf8("OK"), 150L, () -> false);

            assertEquals(RemoteSession.FlowWriteResult.ABORTED, result,
                    "a transport-closed unresolved acknowledgement must be aborted");
            assertEquals(1, fixture.blocker().writes.get(),
                    "the write was submitted before the deadline");
            assertTrue(fixture.blocker().writeSeen.await(5, TimeUnit.SECONDS));
            assertFalse(fixture.blocker().heldPromise.get().isSuccess(),
                    "the delayed write promise must not complete as a successful ACK");
            awaitCondition(() -> !session.isOpen(), 5_000L);
            assertFalse(session.isOpen(), "an unresolved submitted write must close the transport");
            awaitCondition(() -> session.pendingOutboundBytes() == 0L, 5_000L);
            assertEquals(0L, session.pendingOutboundBytes());
        }
    }

    @Test
    void submittedWriteUnresolvedAfterTransportCloseAbortsAndClosesConnection() throws Exception {
        try (ChannelFixture fixture = new ChannelFixture(true, true)) {
            final NettyRemoteSession session = fixture.session();
            final RemoteSession.FlowWriteResult result = session.sendFlowControlled("BUS_SHUTDOWN_ACK",
                    RemoteProtocol.payloadUtf8("OK"), 150L, () -> false);

            assertEquals(RemoteSession.FlowWriteResult.ABORTED, result,
                    "an unresolved submitted write must abort and close the transport");
            assertTrue(fixture.blocker().writeSeen.await(5, TimeUnit.SECONDS));
            assertFalse(fixture.blocker().heldPromise.get().isSuccess(),
                    "the held acknowledgement must not be reported as a successful write");
            awaitCondition(() -> !session.isOpen(), 5_000L);
            assertFalse(session.isOpen(), "unresolved submitted writes must close the transport");
            awaitCondition(() -> session.pendingOutboundBytes() == 0L, 5_000L);
            assertEquals(0L, session.pendingOutboundBytes(),
                    "an unresolved aborted write must release its outbound byte reservation exactly once");
        }
    }

    @Test
    void lateSuccessfulWriteForwardsBytesToPeerBeforeReportingCommitted() throws Exception {
        try (ChannelFixture fixture = new ChannelFixture(true, false, 400L)) {
            final NettyRemoteSession session = fixture.session();
            final RemoteSession.FlowWriteResult result = session.sendFlowControlled("BUS_SHUTDOWN_ACK",
                    RemoteProtocol.payloadUtf8("OK"), 150L, () -> false);

            assertEquals(RemoteSession.FlowWriteResult.COMMITTED, result,
                    "a write that succeeds during graceful close must report success");
            assertTrue(fixture.awaitPeerReceived(5_000L),
                    "the graceful close path must deliver the held frame to the peer before closing");
            assertTrue(fixture.received().contains("BUS_SHUTDOWN_ACK"),
                    "the peer must observe the acknowledged frame bytes");
            assertEquals(0L, session.pendingOutboundBytes());
        }
    }

    @Test
    void closeThatNeverSettlesFallsBackToBoundedForcedClose() throws Exception {
        try (ChannelFixture fixture = new ChannelFixture(true, true, 0L, true)) {
            final NettyRemoteSession session = fixture.session();
            final long start = System.nanoTime();
            final RemoteSession.FlowWriteResult result = session.sendFlowControlled("BUS_SHUTDOWN_ACK",
                    RemoteProtocol.payloadUtf8("OK"), 200L, () -> false);
            final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertEquals(RemoteSession.FlowWriteResult.ABORTED, result,
                    "an unsettled close must terminate as an aborted write");
            assertTrue(elapsedMillis < 5_000L,
                    "forced close fallback must bound the terminal wait, took " + elapsedMillis + "ms");
            awaitCondition(() -> !session.isOpen(), 5_000L);
            assertFalse(session.isOpen(), "forced fallback must close the transport");
            assertFalse(fixture.blocker().heldPromise.get().isSuccess(),
                    "an unresolved held write must never be reported as successful");
            assertTrue(fixture.awaitChannelInactive(5_000L),
                    "normal terminal close must complete channelInactive teardown");
            awaitCondition(() -> session.pendingOutboundBytes() == 0L, 5_000L);
            assertEquals(0L, session.pendingOutboundBytes());
        }
    }


    @Test
    void lateSuccessfulWriteDuringGracefulCloseIsReportedAsCommitted() throws Exception {
        try (ChannelFixture fixture = new ChannelFixture(true, false, 700L)) {
            final NettyRemoteSession session = fixture.session();
            final RemoteSession.FlowWriteResult result = session.sendFlowControlled("BUS_SHUTDOWN_ACK",
                    RemoteProtocol.payloadUtf8("OK"), 150L, () -> false);

            assertEquals(RemoteSession.FlowWriteResult.COMMITTED, result,
                    "a submitted write that succeeds during close must be reported as committed");
            assertTrue(fixture.blocker().writeSeen.await(5, TimeUnit.SECONDS));
            assertTrue(fixture.blocker().heldPromise.get().isSuccess());
            awaitCondition(() -> session.pendingOutboundBytes() == 0L, 5_000L);
            assertEquals(0L, session.pendingOutboundBytes());
        }
    }

    @Test
    void interruptionSettlesSubmittedWriteAndPreservesInterrupt() throws Exception {
        try (ChannelFixture fixture = new ChannelFixture(true, false, 700L)) {
            final NettyRemoteSession session = fixture.session();
            final AtomicReference<RemoteSession.FlowWriteResult> result = new AtomicReference<>();
            final AtomicReference<Boolean> interruptPreserved = new AtomicReference<>();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread caller = new Thread(() -> {
                try {
                    result.set(session.sendFlowControlled("BUS_SHUTDOWN_ACK",
                            RemoteProtocol.payloadUtf8("OK"), 5_000L, () -> false));
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                } catch (final Throwable t) {
                    failure.set(t);
                }
            }, "netty-flow-control-interrupt-test");
            caller.start();
            assertTrue(fixture.blocker().writeSeen.await(5, TimeUnit.SECONDS));
            Thread.sleep(250L);
            assertTrue(fixture.blocker().writeSeen.getCount() == 0L);
            caller.interrupt();
            caller.join(5_000L);
            assertTrue(!caller.isAlive(), "interrupted flow-controlled send must settle");
            assertTrue(failure.get() == null, "interrupted send must not escape with an exception");
            assertEquals(RemoteSession.FlowWriteResult.COMMITTED, result.get(),
                    "an in-flight write that succeeds must still report its terminal outcome");
            assertTrue(Boolean.TRUE.equals(interruptPreserved.get()), "interrupt status must be preserved");
        }
    }


    @Test
    void stalledEventLoopWithSubmittedWriteReportsIndeterminateWithoutReleasingReservation() throws Exception {
        try (ChannelFixture fixture = new ChannelFixture(true, true)) {
            final NettyRemoteSession session = fixture.session();
            final AtomicReference<RemoteSession.FlowWriteResult> result = new AtomicReference<>();
            final AtomicReference<Throwable> failure = new AtomicReference<>();
            final Thread caller = new Thread(() -> {
                try {
                    result.set(session.sendFlowControlled("BUS_SHUTDOWN_ACK",
                            RemoteProtocol.payloadUtf8("OK"), 150L, () -> false));
                } catch (final Throwable t) {
                    failure.set(t);
                }
            }, "netty-flow-control-stalled-loop-test");
            caller.start();
            assertTrue(fixture.blocker().writeSeen.await(5, TimeUnit.SECONDS));
            final CountDownLatch stalled = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            fixture.context().executor().execute(() -> {
                stalled.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(stalled.await(5, TimeUnit.SECONDS));
            caller.join(6_000L);
            assertFalse(caller.isAlive(), "send must return when the terminal close deadline expires");
            assertNull(failure.get(), "indeterminate send must not throw");
            assertEquals(RemoteSession.FlowWriteResult.INDETERMINATE, result.get(),
                    "an unresolved write on a stalled active transport must be indeterminate");
            assertTrue(session.isOpen(), "indeterminate write must not pretend the transport closed");
            assertTrue(session.pendingOutboundBytes() > 0L,
                    "indeterminate write must retain its outbound reservation until transport teardown");
            release.countDown();
            awaitCondition(() -> session.pendingOutboundBytes() == 0L, 5_000L);
            assertEquals(0L, session.pendingOutboundBytes(),
                    "terminal channel teardown must release an unresolved indeterminate reservation");
            assertTrue(fixture.awaitChannelInactive(5_000L),
                    "resuming the stalled loop must complete normal channel teardown");
        }
    }

    private static void awaitCondition(final BooleanSupplier condition, final long timeoutMillis)
            throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean());
    }

    private static final class ChannelFixture implements AutoCloseable {
        private final EventLoopGroup serverGroup = new NioEventLoopGroup(1);
        private final EventLoopGroup clientGroup = new NioEventLoopGroup(1);
        private final HoldingOutboundHandler blocker;
        private final Channel serverChannel;
        private final Channel clientChannel;
        private final ChannelHandlerContext context;
        private final NettyRemoteSession session;
        private final StringBuffer received = new StringBuffer();
        private final CountDownLatch receivedLatch = new CountDownLatch(1);
        private final CountDownLatch channelInactive = new CountDownLatch(1);

        private ChannelFixture(final boolean holdWrites, final boolean ignoreHeldOnClose) throws Exception {
            this(holdWrites, ignoreHeldOnClose, 0L, false);
        }

        private ChannelFixture(final boolean holdWrites, final boolean ignoreHeldOnClose,
                               final long gracefulCloseDelayMillis) throws Exception {
            this(holdWrites, ignoreHeldOnClose, gracefulCloseDelayMillis, false);
        }

        private ChannelFixture(final boolean holdWrites, final boolean ignoreHeldOnClose,
                               final long gracefulCloseDelayMillis, final boolean neverCompleteClose)
                throws Exception {
            blocker = new HoldingOutboundHandler(holdWrites, ignoreHeldOnClose, gracefulCloseDelayMillis,
                    neverCompleteClose);

            final ServerBootstrap serverBootstrap = new ServerBootstrap();
            serverBootstrap.group(serverGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(final SocketChannel ch) {
                            ch.pipeline().addLast(new LineBasedFrameDecoder(64 * 1024, true, true));
                            ch.pipeline().addLast(new StringDecoder(StandardCharsets.UTF_8));
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
                                    synchronized (received) {
                                        received.append(msg);
                                    }
                                    receivedLatch.countDown();
                                }
                            });
                        }
                    });
            serverChannel = serverBootstrap.bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();

            final AtomicReference<ChannelHandlerContext> contextRef = new AtomicReference<>();
            final Bootstrap clientBootstrap = new Bootstrap();
            clientBootstrap.group(clientGroup)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(final SocketChannel ch) {
                            ch.pipeline().addLast("encoder", new StringEncoder(StandardCharsets.UTF_8));
                            ch.pipeline().addLast("blocker", blocker);
                            ch.pipeline().addLast("session", new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
                                    channelInactive.countDown();
                                    super.channelInactive(ctx);
                                }
                            });
                            contextRef.set(ch.pipeline().context("session"));
                        }
                    });
            clientChannel = clientBootstrap.connect(serverChannel.localAddress()).sync().channel();
            context = contextRef.get();
            session = new NettyRemoteSession(context, RemoteChannel.BUS,
                    "0123456789abcdef0123456789abcdef", 'S', "principal",
                    Collections.singleton(RemoteCapability.BUS), null, null, LIMITS, reason -> {
                    });
        }

        private NettyRemoteSession session() {
            return session;
        }

        private ChannelHandlerContext context() {
            return context;
        }

        private HoldingOutboundHandler blocker() {
            return blocker;
        }

        private boolean awaitPeerReceived(final long timeoutMillis) throws InterruptedException {
            return receivedLatch.await(timeoutMillis, TimeUnit.MILLISECONDS);
        }

        private String received() {
            synchronized (received) {
                return received.toString();
            }
        }

        private boolean awaitChannelInactive(final long timeoutMillis) throws InterruptedException {
            return channelInactive.await(timeoutMillis, TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() {
            clientChannel.close().syncUninterruptibly();
            serverChannel.close().syncUninterruptibly();
            clientGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).syncUninterruptibly();
            serverGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    private static final class HoldingOutboundHandler extends ChannelOutboundHandlerAdapter {
        private final boolean holdWrites;
        private final boolean ignoreHeldOnClose;
        private final long gracefulCloseDelayMillis;
        private final boolean neverCompleteClose;
        private final AtomicInteger writes = new AtomicInteger();
        private final CountDownLatch writeSeen = new CountDownLatch(1);
        private final AtomicReference<ChannelPromise> heldPromise = new AtomicReference<>();
        private final AtomicReference<Object> heldMsg = new AtomicReference<>();
        private final AtomicInteger closeCalls = new AtomicInteger();

        private HoldingOutboundHandler(final boolean holdWrites, final boolean ignoreHeldOnClose,
                                       final long gracefulCloseDelayMillis, final boolean neverCompleteClose) {
            this.holdWrites = holdWrites;
            this.ignoreHeldOnClose = ignoreHeldOnClose;
            this.gracefulCloseDelayMillis = gracefulCloseDelayMillis;
            this.neverCompleteClose = neverCompleteClose;
        }

        @Override
        public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) {
            writes.incrementAndGet();
            if (holdWrites) {
                heldMsg.set(msg);
                heldPromise.set(promise);
                writeSeen.countDown();
                return;
            }
            ctx.write(msg, promise);
        }

        @Override
        public void close(final ChannelHandlerContext ctx, final ChannelPromise promise) {
            if (neverCompleteClose && closeCalls.getAndIncrement() == 0) {
                return;
            }
            final ChannelPromise held = heldPromise.get();
            if (held != null && gracefulCloseDelayMillis > 0L) {
                ctx.executor().schedule(() -> ctx.writeAndFlush(heldMsg.get()).addListener(result -> {
                    held.trySuccess();
                    ctx.close(promise);
                }), gracefulCloseDelayMillis, TimeUnit.MILLISECONDS);
                return;
            }
            if (held != null && !ignoreHeldOnClose) {
                held.tryFailure(new ClosedChannelException());
            }
            ctx.close(promise);
        }
    }
}
