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

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Direction-specific protocol opcodes.
 */
public final class RemoteOpcodes {

    public static final String PING = "PING";
    public static final String PONG = "PONG";

    public static final String BUS_DATABASE = "BUS_DATABASE";
    public static final String BUS_TYPE = "BUS_TYPE";
    public static final String BUS_MESSAGE = "BUS_MESSAGE";
    public static final String BUS_SHUTDOWN = "BUS_SHUTDOWN";
    public static final String BUS_SHUTDOWN_ACK = "BUS_SHUTDOWN_ACK";
    public static final String BUS_SHUTTING_DOWN = "BUS_SHUTTING_DOWN";

    public static final String LOCK = "LOCK";
    public static final String LOCK_RESULT = "LOCK_RESULT";

    public static final String ATTACH_UPLOAD_BEGIN = "ATTACH_UPLOAD_BEGIN";
    public static final String ATTACH_UPLOAD_READY = "ATTACH_UPLOAD_READY";
    public static final String ATTACH_UPLOAD_CHUNK = "ATTACH_UPLOAD_CHUNK";
    public static final String ATTACH_UPLOAD_END = "ATTACH_UPLOAD_END";
    public static final String ATTACH_UPLOAD_DONE = "ATTACH_UPLOAD_DONE";
    public static final String ATTACH_UPLOAD_ERROR = "ATTACH_UPLOAD_ERROR";
    public static final String ATTACH_DOWNLOAD = "ATTACH_DOWNLOAD";
    public static final String ATTACH_DOWNLOAD_BEGIN = "ATTACH_DOWNLOAD_BEGIN";
    public static final String ATTACH_DOWNLOAD_CHUNK = "ATTACH_DOWNLOAD_CHUNK";
    public static final String ATTACH_DOWNLOAD_END = "ATTACH_DOWNLOAD_END";
    public static final String ATTACH_DOWNLOAD_ERROR = "ATTACH_DOWNLOAD_ERROR";
    public static final String ATTACH_DELETE = "ATTACH_DELETE";
    public static final String ATTACH_DELETE_DONE = "ATTACH_DELETE_DONE";
    public static final String ATTACH_ERROR = "ATTACH_ERROR";

    private static final Set<String> BUS_CLIENT = Set.of(BUS_MESSAGE, BUS_SHUTDOWN, PING, PONG);
    private static final Set<String> BUS_SERVER = Set.of(BUS_DATABASE, BUS_TYPE, BUS_MESSAGE, BUS_SHUTDOWN_ACK,
            BUS_SHUTTING_DOWN, PING, PONG);
    private static final Set<String> LOCK_CLIENT = Set.of(LOCK, PING, PONG);
    private static final Set<String> LOCK_SERVER = Set.of(LOCK_RESULT, PING, PONG);
    private static final Set<String> ATTACHMENT_CLIENT = Set.of(ATTACH_UPLOAD_BEGIN, ATTACH_UPLOAD_CHUNK,
            ATTACH_UPLOAD_END, ATTACH_DOWNLOAD, ATTACH_DELETE, PING, PONG);
    private static final Set<String> ATTACHMENT_SERVER = Set.of(ATTACH_UPLOAD_READY, ATTACH_UPLOAD_DONE,
            ATTACH_UPLOAD_ERROR, ATTACH_DOWNLOAD_BEGIN, ATTACH_DOWNLOAD_CHUNK, ATTACH_DOWNLOAD_END,
            ATTACH_DOWNLOAD_ERROR, ATTACH_DELETE_DONE, ATTACH_ERROR, PING, PONG);

    private RemoteOpcodes() {
    }

    public static Set<String> clientOpcodes(final RemoteChannel channel) {
        return switch (channel) {
            case BUS -> BUS_CLIENT;
            case LOCK -> LOCK_CLIENT;
            case ATTACHMENT -> ATTACHMENT_CLIENT;
            case DATA -> Collections.emptySet();
        };
    }

    public static Set<String> serverOpcodes(final RemoteChannel channel) {
        return switch (channel) {
            case BUS -> BUS_SERVER;
            case LOCK -> LOCK_SERVER;
            case ATTACHMENT -> ATTACHMENT_SERVER;
            case DATA -> Collections.emptySet();
        };
    }

    public static boolean isHeartbeat(final String opcode) {
        return PING.equals(opcode) || PONG.equals(opcode);
    }

    public static Set<String> allOpcodes() {
        final Set<String> all = new HashSet<>();
        all.addAll(BUS_CLIENT);
        all.addAll(BUS_SERVER);
        all.addAll(LOCK_CLIENT);
        all.addAll(LOCK_SERVER);
        all.addAll(ATTACHMENT_CLIENT);
        all.addAll(ATTACHMENT_SERVER);
        return Collections.unmodifiableSet(all);
    }
}
