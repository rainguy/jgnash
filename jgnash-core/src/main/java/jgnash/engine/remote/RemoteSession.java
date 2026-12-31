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

    /**
     * Terminal outcome of a flow-controlled write.
     *
     * <p>{@code COMMITTED} means the bytes were accepted by the transport and the write completed.
     * {@code ABORTED} means the frame was never submitted or the transport was confirmed closed or
     * failed before delivery. {@code INDETERMINATE} means the terminal wait expired while the
     * transport was still active and the submitted write could still complete; callers must fence
     * the session and must not assume the frame was either delivered or rejected.
     */
    enum FlowWriteResult {
        COMMITTED,
        ABORTED,
        INDETERMINATE
    }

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

    /**
     * Reports a resource overload (capacity exhaustion) and closes the session without
     * charging failed-authentication backoff for the shared peer address.
     */
    default void failOverload(String reason) {
        failProtocol(reason);
    }

    void close();

    default void setReadsPaused(boolean paused) {
    }

    /**
     * Sends a frame after waiting for bounded outbound capacity and waits until the transport
     * reports the frame written, the timeout elapses, cancellation is observed, or the session closes.
     *
     * @param opcode frame opcode
     * @param payload frame payload
     * @param timeoutMillis maximum time to wait for capacity and write completion
     * @param cancelled cancellation predicate checked while waiting
     * @return {@code COMMITTED} when the frame was accepted and its write completed; {@code ABORTED}
     * when cancelled or confirmed undeliverable; {@code INDETERMINATE} when the terminal wait
     * expired without confirmed delivery or confirmed transport closure
     */
    default FlowWriteResult sendFlowControlled(final String opcode, final byte[] payload, final long timeoutMillis,
                                               final java.util.function.BooleanSupplier cancelled)
            throws RemoteSecurityException, InterruptedException {
        if (cancelled != null && cancelled.getAsBoolean()) {
            return FlowWriteResult.ABORTED;
        }
        send(opcode, payload);
        return FlowWriteResult.COMMITTED;
    }

    default long pendingOutboundBytes() {
        return 0L;
    }

    default long maxPendingOutboundBytes() {
        return Long.MAX_VALUE;
    }
}
