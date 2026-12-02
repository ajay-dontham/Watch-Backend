package com.watchparty.backend.dto;

/** Sent privately to {@code /user/queue/errors} when a WebSocket message from that client was rejected. */
public record SocketError(String message) {
}
