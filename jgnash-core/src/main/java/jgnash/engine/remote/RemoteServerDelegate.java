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

/**
 * Server-side channel handler associated with one authenticated session.
 *
 * <p>Callbacks are invoked from the Netty event loop. Implementations must offload
 * blocking work to a bounded executor or virtual threads.
 */
public interface RemoteServerDelegate {

    void onSessionEstablished(RemoteSession session) throws Exception;

    void onFrame(RemoteSession session, RemoteFrame frame);

    void onClosed(RemoteSession session);
}
