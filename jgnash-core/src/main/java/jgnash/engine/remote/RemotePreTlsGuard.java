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

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/**
 * Runs before the TLS handler: enforces connection limits/backoff and bounds
 * unauthenticated TLS+hello work with a handshake timer.
 */
final class RemotePreTlsGuard extends ChannelInboundHandlerAdapter {

    private static final Logger logger = Logger.getLogger(RemotePreTlsGuard.class.getName());

    private final RemoteConnectionLimiter limiter;
    private final RemoteChannel channel;
    private final int handshakeTimeoutMillis;
    private final AtomicBoolean failureRecorded = new AtomicBoolean(false);

    private ChannelHandlerContext context;
    private RemoteConnectionLimiter.Reservation reservation;
    private ScheduledFuture<?> handshakeTimer;
    private String ip = "unknown";
    private boolean authenticated;

    RemotePreTlsGuard(final RemoteConnectionLimiter limiter, final RemoteChannel channel,
                      final int handshakeTimeoutMillis) {
        this.limiter = limiter;
        this.channel = channel;
        this.handshakeTimeoutMillis = handshakeTimeoutMillis;
    }

    @Override
    public void channelActive(final ChannelHandlerContext ctx) {
        this.context = ctx;
        this.ip = remoteIp(ctx.channel().remoteAddress());
        this.reservation = limiter.tryAcquire(channel, ip);
        if (reservation == null) {
            logger.warning("Remote " + channel + " connection rejected by connection limit or backoff");
            ctx.close();
            return;
        }
        handshakeTimer = ctx.executor().schedule(() -> {
            if (!authenticated) {
                recordFailure();
                if (context != null) {
                    context.close();
                }
            }
        }, handshakeTimeoutMillis, TimeUnit.MILLISECONDS);
        ctx.fireChannelActive();
    }

    void markAuthenticated() {
        if (authenticated) {
            return;
        }
        authenticated = true;
        if (handshakeTimer != null) {
            handshakeTimer.cancel(false);
        }
        if (reservation != null) {
            reservation.markAuthenticated();
        }
        limiter.recordSuccess(ip);
    }

    void recordFailure() {
        if (reservation == null) {
            return;
        }
        if (failureRecorded.compareAndSet(false, true)) {
            limiter.recordFailure(ip);
        }
    }

    String ip() {
        return ip;
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        if (handshakeTimer != null) {
            handshakeTimer.cancel(false);
        }
        if (reservation != null) {
            reservation.release();
        }
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        if (!authenticated) {
            recordFailure();
        }
        ctx.close();
    }

    static String remoteIp(final SocketAddress address) {
        if (address instanceof InetSocketAddress inetSocketAddress) {
            if (inetSocketAddress.getAddress() != null) {
                return inetSocketAddress.getAddress().getHostAddress();
            }
            return inetSocketAddress.getHostString();
        }
        return String.valueOf(address);
    }
}
