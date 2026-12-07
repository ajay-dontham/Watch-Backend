package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Sent privately to {@code /user/queue/errors} when a WebSocket message from that client was rejected.
 *
 * @param message     what to tell the person
 * @param destination where the rejected message was sent, such as {@code /app/rooms/7A4GLQ/playback},
 *                    so a client can tell a refused chat message from a refused playback command
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SocketError(String message, String destination) {

    public SocketError(String message) {
        this(message, null);
    }
}
