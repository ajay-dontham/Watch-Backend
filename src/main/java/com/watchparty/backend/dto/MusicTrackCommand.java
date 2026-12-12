package com.watchparty.backend.dto;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/**
 * Puts a music room on another song of its queue (next, previous, or one picked from the queue), sent
 * to {@code /app/rooms/{code}/music/track}. The song starts from the beginning.
 *
 * @param playing whether it starts playing (null: as the room was)
 * @param version the {@code playbackVersion} the person acted from (see {@link MusicPlaybackCommand})
 */
public record MusicTrackCommand(
        @NotNull UUID trackId,
        Boolean playing,
        Long version
) {
}
