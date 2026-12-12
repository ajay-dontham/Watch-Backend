package com.watchparty.backend.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.util.UUID;

/**
 * Play, pause or seek in a music room, sent over the room's WebSocket to
 * {@code /app/rooms/{code}/music/playback}. Like a video room's {@link PlaybackCommand}, it carries the
 * full picture (playing or not, and where) and the version of the state it was made from; and the
 * song it is about, so a command made for a song the room has already left cannot touch the next one.
 *
 * @param trackId the song the person was listening to
 * @param version the {@code playbackVersion} of the state they acted from; a command from an older
 *                version is refused when someone else changed the playback since
 */
public record MusicPlaybackCommand(
        @NotNull UUID trackId,
        @NotNull Boolean playing,
        @NotNull @PositiveOrZero @Max(MusicPlaybackCommand.MAX_POSITION_MS) Long positionMs,
        Long version
) {

    /** No song is longer than a day. */
    public static final long MAX_POSITION_MS = 86_400_000L;
}
