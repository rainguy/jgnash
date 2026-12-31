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

import java.nio.charset.StandardCharsets;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.LineBasedFrameDecoder;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.handler.ssl.SslHandler;

/**
 * Shared secure Netty server pipeline assembly.
 */
public final class RemoteNettySupport {

    private RemoteNettySupport() {
    }

    public static void initializeServerChannel(final SocketChannel socketChannel,
                                               final RemoteSecurityContext security,
                                               final RemoteConnectionLimiter limiter,
                                               final RemoteChannel channel,
                                               final RemoteServerDelegate delegate) {
        final RemoteLimits limits = security.limits();
        final RemotePreTlsGuard guard =
                new RemotePreTlsGuard(limiter, channel, limits.handshakeTimeoutMillis());
        socketChannel.pipeline().addLast("guard", guard);

        final SslHandler sslHandler = new SslHandler(security.newServerEngine());
        sslHandler.setHandshakeTimeoutMillis(limits.handshakeTimeoutMillis());
        socketChannel.pipeline().addLast("ssl", sslHandler);

        socketChannel.pipeline().addLast("framer",
                new LineBasedFrameDecoder(limits.maxFrameBytes(), true, true));
        socketChannel.pipeline().addLast("decoder", new StringDecoder(StandardCharsets.UTF_8));
        socketChannel.pipeline().addLast("encoder", new StringEncoder(StandardCharsets.UTF_8));

        final RemoteServerSessionHandler sessionHandler =
                new RemoteServerSessionHandler(security, channel, guard, delegate);
        socketChannel.pipeline().addLast("session", sessionHandler);
        sslHandler.handshakeFuture().addListener(future -> {
            if (future.isSuccess()) {
                sessionHandler.onTlsHandshakeSuccessAsync();
            } else {
                sessionHandler.onTlsHandshakeFailureAsync(future.cause());
            }
        });
    }

    public static String remoteIp(final java.net.SocketAddress address) {
        return RemotePreTlsGuard.remoteIp(address);
    }
}
