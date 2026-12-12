package com.watchparty.backend.dto;

import jakarta.validation.constraints.NotNull;

/**
 * Tells the room that this listener's player is waiting for data (or is not any more), sent to
 * {@code /app/rooms/{code}/music/buffering}. Only shown to the others; it changes nothing.
 */
public record MusicBufferingCommand(@NotNull Boolean buffering) {
}
