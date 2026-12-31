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

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NettyRemoteSessionOrderingTest {

    @Test
    void sequenceAssignmentAndWriteOrderStayConsistentUnderConcurrency() throws Exception {
        final EventLoopGroup group = new DefaultEventLoopGroup(2);
        final List<String> written = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch wrote = new CountDownLatch(100);
        final LocalAddress address = new LocalAddress("ordering-test-" + System.nanoTime());
        try {
            final Channel serverChannel = new ServerBootstrap()
                    .group(group)
                    .channel(LocalServerChannel.class)
                    .childHandler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(final LocalChannel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                        }
                    })
                    .bind(address).sync().channel();
            final Channel clientChannel = new Bootstrap()
                    .group(group)
                    .channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(final LocalChannel ch) {
                            ch.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                                @Override
                                public void write(final ChannelHandlerContext ctx, final Object msg,
                                                  final ChannelPromise promise) {
                                    written.add(String.valueOf(msg).trim());
                                    promise.setSuccess();
                                    wrote.countDown();
                                }
                            });
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                        }
                    })
                    .connect(address).sync().channel();
            final ChannelHandlerContext context = clientChannel.pipeline().lastContext();
            final NettyRemoteSession session = new NettyRemoteSession(context, RemoteChannel.BUS,
                    "0123456789abcdef0123456789abcdef", 'S', "tester",
                    EnumSet.of(RemoteCapability.BUS), null, null, RemoteLimits.defaults(), reason -> { });
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(2);
            final java.util.concurrent.atomic.AtomicReference<Throwable> error =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final Runnable sender = () -> {
                try {
                    start.await();
                    for (int i = 0; i < 50; i++) {
                        session.send(RemoteOpcodes.PING, new byte[0]);
                    }
                } catch (final Throwable e) {
                    error.compareAndSet(null, e);
                } finally {
                    done.countDown();
                }
            };
            final Thread first = new Thread(sender);
            final Thread second = new Thread(sender);
            first.start();
            second.start();
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertTrue(error.get() == null, String.valueOf(error.get()));
            assertTrue(wrote.await(5, TimeUnit.SECONDS), "all frames must be written; got " + written.size());
            long expected = 1L;
            for (final String line : written) {
                final String[] tokens = line.split(" ");
                assertEquals("JGNASH-FRAME/1", tokens[0]);
                assertEquals(RemoteOpcodes.PING, tokens[5]);
                assertEquals(expected, Long.parseLong(tokens[4]),
                        "wire order must match monotonically assigned sequence numbers");
                expected++;
            }
            assertEquals(101L, expected);
            clientChannel.close().sync();
            serverChannel.close().sync();
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    void inLoopSendDoesNotOvertakeOffLoopSendQueuedOnSameEventLoop() throws Exception {
        final EventLoopGroup group = new DefaultEventLoopGroup(1);
        final List<String> written = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch wrote = new CountDownLatch(2);
        final LocalAddress address = new LocalAddress("ordering-in-loop-" + System.nanoTime());
        try {
            final Channel serverChannel = new ServerBootstrap()
                    .group(group)
                    .channel(LocalServerChannel.class)
                    .childHandler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(final LocalChannel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                        }
                    })
                    .bind(address).sync().channel();
            final Channel clientChannel = new Bootstrap()
                    .group(group)
                    .channel(LocalChannel.class)
                    .handler(new ChannelInitializer<LocalChannel>() {
                        @Override
                        protected void initChannel(final LocalChannel ch) {
                            ch.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                                @Override
                                public void write(final ChannelHandlerContext ctx, final Object msg,
                                                  final ChannelPromise promise) {
                                    written.add(String.valueOf(msg).trim());
                                    promise.setSuccess();
                                    wrote.countDown();
                                }
                            });
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                        }
                    })
                    .connect(address).sync().channel();
            final ChannelHandlerContext context = clientChannel.pipeline().lastContext();
            final NettyRemoteSession session = new NettyRemoteSession(context, RemoteChannel.BUS,
                    "0123456789abcdef0123456789abcdef", 'S', "tester",
                    EnumSet.of(RemoteCapability.BUS), null, null, RemoteLimits.defaults(), reason -> { });
            final CountDownLatch loopHeld = new CountDownLatch(1);
            final CountDownLatch workerSendReturned = new CountDownLatch(1);
            final CountDownLatch inLoopSendDone = new CountDownLatch(1);
            final java.util.concurrent.atomic.AtomicReference<Throwable> error =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final EventLoop loop = clientChannel.eventLoop();
            loop.execute(() -> {
                try {
                    loopHeld.countDown();
                    if (!workerSendReturned.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("worker send was not queued while the loop was held");
                    }
                    session.send(RemoteOpcodes.PONG, new byte[0]);
                } catch (final Throwable t) {
                    error.compareAndSet(null, t);
                } finally {
                    inLoopSendDone.countDown();
                }
            });
            assertTrue(loopHeld.await(5, TimeUnit.SECONDS));
            // Off-loop send queues writeFrame onto the held event loop.
            session.send(RemoteOpcodes.PING, new byte[0]);
            workerSendReturned.countDown();
            assertTrue(inLoopSendDone.await(5, TimeUnit.SECONDS));
            assertTrue(error.get() == null, String.valueOf(error.get()));
            assertTrue(wrote.await(5, TimeUnit.SECONDS), "both frames must be written; got " + written.size());
            assertEquals(2, written.size());
            final String[] first = written.get(0).split(" ");
            final String[] second = written.get(1).split(" ");
            assertEquals(RemoteOpcodes.PING, first[5],
                    "off-loop frame queued first must not be overtaken by the in-loop send");
            assertEquals(RemoteOpcodes.PONG, second[5]);
            assertEquals(1L, Long.parseLong(first[4]));
            assertEquals(2L, Long.parseLong(second[4]));
            clientChannel.close().sync();
            serverChannel.close().sync();
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }
}
