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

import java.security.cert.X509Certificate;
import java.util.Set;

/**
 * Authenticated remote session bound to one TLS connection and server-assigned session id.
 */
public interface RemoteSession {

    String getSessionId();

    String getPrincipal();

    Set<RemoteCapability> getCapabilities();

    X509Certificate getPeerCertificate();

    RemoteChannel getChannel();

    String getRemoteAddress();

    boolean isOpen();

    void send(String opcode, byte[] payload) throws RemoteSecurityException;

    void requireCapability(RemoteCapability capability) throws RemoteSecurityException;

    void failProtocol(String reason);

    void close();

    default void setReadsPaused(boolean paused) {
    }
}
