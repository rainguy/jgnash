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

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Secure remote protocol version, handshake, and authenticated envelope codec.
 *
 * <p>Frame: {@code JGNASH-FRAME/1 <C|S> <channel> <sessionId> <sequence> <opcode> <base64-payload>}
 */
public final class RemoteProtocol {

    public static final String VERSION = "1";
    public static final String FRAME_PREFIX = "JGNASH-FRAME/" + VERSION + " ";
    public static final String HELLO_PREFIX = "JGNASH-REMOTE/" + VERSION + " HELLO ";
    public static final String WELCOME_PREFIX = "JGNASH-REMOTE/" + VERSION + " WELCOME ";
    public static final int MAX_HELLO_BYTES = 256;
    public static final int TOKEN_BYTES = 16;
    public static final int TOKEN_HEX_LENGTH = TOKEN_BYTES * 2;
    public static final int ATTACHMENT_CHUNK_SIZE = 4096;

    private static final Pattern SESSION_PATTERN = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern OPCODE_PATTERN = Pattern.compile("[A-Z0-9_]{1,64}");
    private static final Pattern BASE64_URL_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Hello(RemoteChannel channel, String nonce) {
    }

    public record Welcome(String sessionId, String serverNonce) {
    }

    private RemoteProtocol() {
    }

    public static String newToken() {
        final byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        final StringBuilder builder = new StringBuilder(TOKEN_HEX_LENGTH);
        for (final byte value : bytes) {
            builder.append(Character.forDigit((value >> 4) & 0xf, 16));
            builder.append(Character.forDigit(value & 0xf, 16));
        }
        return builder.toString();
    }

    public static String encodeHello(final RemoteChannel channel, final String nonce) throws RemoteSecurityException {
        validateToken(nonce);
        if (channel == RemoteChannel.DATA) {
            throw new RemoteSecurityException("DATA channel does not use the envelope handshake");
        }
        return HELLO_PREFIX + channel.name() + ' ' + nonce;
    }

    public static Hello parseHello(final String line, final RemoteChannel expectedChannel)
            throws RemoteSecurityException {
        if (line == null || line.length() > MAX_HELLO_BYTES || !line.startsWith(HELLO_PREFIX)) {
            throw new RemoteSecurityException("Unsupported or malformed remote protocol hello");
        }
        final String[] fields = strictFields(line.substring(HELLO_PREFIX.length()), 2);
        final RemoteChannel channel;
        try {
            channel = RemoteChannel.valueOf(fields[0]);
        } catch (final IllegalArgumentException e) {
            throw new RemoteSecurityException("Unknown remote protocol channel in hello");
        }
        if (channel != expectedChannel || channel == RemoteChannel.DATA) {
            throw new RemoteSecurityException("Remote protocol channel mismatch in hello");
        }
        validateToken(fields[1]);
        return new Hello(channel, fields[1]);
    }

    public static String encodeWelcome(final String sessionId, final String serverNonce)
            throws RemoteSecurityException {
        validateSessionId(sessionId);
        validateToken(serverNonce);
        return WELCOME_PREFIX + sessionId + ' ' + serverNonce;
    }

    public static Welcome parseWelcome(final String line) throws RemoteSecurityException {
        if (line == null || line.length() > MAX_HELLO_BYTES || !line.startsWith(WELCOME_PREFIX)) {
            throw new RemoteSecurityException("Unsupported or malformed remote protocol welcome");
        }
        final String[] fields = strictFields(line.substring(WELCOME_PREFIX.length()), 2);
        validateSessionId(fields[0]);
        validateToken(fields[1]);
        return new Welcome(fields[0], fields[1]);
    }

    public static String encodeFrame(final RemoteFrame frame, final int maxMessageBytes) throws RemoteSecurityException {
        validateFrameFields(frame.direction(), frame.channel(), frame.sessionId(), frame.sequence(),
                frame.opcode(), maxMessageBytes);
        final byte[] payload = frame.payload() == null ? new byte[0] : frame.payload();
        return FRAME_PREFIX + frame.direction() + ' ' + frame.channel().name() + ' ' + frame.sessionId() + ' '
                + frame.sequence() + ' ' + frame.opcode() + ' '
                + Base64.getEncoder().encodeToString(payload);
    }

    public static RemoteFrame decodeFrame(final String line, final int maxFrameBytes, final int maxMessageBytes)
            throws RemoteSecurityException {
        if (line == null || line.length() > maxFrameBytes || !line.startsWith(FRAME_PREFIX)) {
            throw new RemoteSecurityException("Unsupported or malformed remote protocol frame");
        }
        final String rest = line.substring(FRAME_PREFIX.length());
        final String[] tokens = new String[5];
        int index = 0;
        for (int i = 0; i < 5; i++) {
            if (index > rest.length()) {
                throw new RemoteSecurityException("Truncated remote protocol frame");
            }
            final int space = rest.indexOf(' ', index);
            if (space <= index) {
                throw new RemoteSecurityException("Malformed remote protocol frame");
            }
            tokens[i] = rest.substring(index, space);
            index = space + 1;
        }
        final String payloadBase64 = rest.substring(index);
        if (payloadBase64.length() > ((maxMessageBytes + 2) / 3) * 4 + 4) {
            throw new RemoteSecurityException("Remote protocol payload exceeds the configured maximum");
        }
        if (tokens[0].length() != 1) {
            throw new RemoteSecurityException("Invalid remote frame direction");
        }
        final char direction = tokens[0].charAt(0);
        final RemoteChannel channel;
        try {
            channel = RemoteChannel.valueOf(tokens[1]);
        } catch (final IllegalArgumentException e) {
            throw new RemoteSecurityException("Unknown remote frame channel");
        }
        final String sessionId = tokens[2];
        validateSessionId(sessionId);
        final long sequence;
        try {
            sequence = Long.parseLong(tokens[3]);
        } catch (final NumberFormatException e) {
            throw new RemoteSecurityException("Invalid remote frame sequence");
        }
        final String opcode = tokens[4];
        final byte[] payload;
        try {
            payload = payloadBase64.isEmpty() ? new byte[0] : Base64.getDecoder().decode(payloadBase64);
        } catch (final IllegalArgumentException e) {
            throw new RemoteSecurityException("Invalid remote frame payload encoding", e);
        }
        validateFrameFields(direction, channel, sessionId, sequence, opcode, maxMessageBytes);
        if (payload.length > maxMessageBytes) {
            throw new RemoteSecurityException("Remote protocol payload exceeds the configured maximum");
        }
        return new RemoteFrame(direction, channel, sessionId, sequence, opcode, payload);
    }

    private static void validateFrameFields(final char direction, final RemoteChannel channel,
                                            final String sessionId, final long sequence,
                                            final String opcode, final int maxMessageBytes)
            throws RemoteSecurityException {
        if (direction != 'C' && direction != 'S') {
            throw new RemoteSecurityException("Invalid remote frame direction");
        }
        if (channel == null || channel == RemoteChannel.DATA) {
            throw new RemoteSecurityException("Invalid remote frame channel");
        }
        validateSessionId(sessionId);
        if (sequence < 1) {
            throw new RemoteSecurityException("Invalid remote frame sequence");
        }
        if (opcode == null || !OPCODE_PATTERN.matcher(opcode).matches()) {
            throw new RemoteSecurityException("Invalid remote frame opcode");
        }
        if (maxMessageBytes <= 0) {
            throw new RemoteSecurityException("Invalid remote message limit");
        }
    }

    public static void validateSessionId(final String sessionId) throws RemoteSecurityException {
        if (sessionId == null || !SESSION_PATTERN.matcher(sessionId).matches()) {
            throw new RemoteSecurityException("Invalid remote session identifier");
        }
    }

    public static void validateToken(final String token) throws RemoteSecurityException {
        if (token == null || !SESSION_PATTERN.matcher(token).matches()) {
            throw new RemoteSecurityException("Invalid remote protocol token");
        }
    }

    public static void validateRequestId(final String requestId) throws RemoteSecurityException {
        if (requestId == null || !REQUEST_ID_PATTERN.matcher(requestId).matches()) {
            throw new RemoteSecurityException("Invalid remote request identifier");
        }
    }

    public static byte[] payloadUtf8(final String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    public static String decodeUtf8(final byte[] payload, final int maxBytes) throws RemoteSecurityException {
        if (payload == null || payload.length > maxBytes) {
            throw new RemoteSecurityException("Remote payload exceeds the configured maximum");
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(payload)).toString();
        } catch (final CharacterCodingException e) {
            throw new RemoteSecurityException("Remote payload is not valid UTF-8", e);
        }
    }

    public static String encodeBase64Url(final String value) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String decodeBase64Url(final String value, final int maxBytes) throws RemoteSecurityException {
        if (value == null || value.isEmpty() || !BASE64_URL_PATTERN.matcher(value).matches()
                || value.length() > ((maxBytes + 2) / 3) * 4 + 4) {
            throw new RemoteSecurityException("Invalid encoded remote value");
        }
        final byte[] decoded;
        try {
            decoded = Base64.getUrlDecoder().decode(value);
        } catch (final IllegalArgumentException e) {
            throw new RemoteSecurityException("Invalid encoded remote value", e);
        }
        return decodeUtf8(decoded, maxBytes);
    }

    public static String[] strictFields(final String value, final int expected) throws RemoteSecurityException {
        if (value == null) {
            throw new RemoteSecurityException("Missing remote protocol fields");
        }
        final String[] parts = value.split(" ", -1);
        if (parts.length != expected) {
            throw new RemoteSecurityException("Malformed remote protocol fields");
        }
        for (final String part : parts) {
            if (part.isEmpty()) {
                throw new RemoteSecurityException("Malformed remote protocol fields");
            }
        }
        return parts;
    }
}
