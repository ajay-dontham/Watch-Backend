package com.watchparty.backend.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.util.UUID;

/**
 * This listener's player reached the end of the song, sent to {@code /app/rooms/{code}/music/ended}.
 * Everyone allowed to control the room sends it when their player ends; the first one moves the room
 * on (to the next song, or paused at the end after the last one), and the others then change nothing.
 *
 * @param trackId    the song that ended
 * @param positionMs where it ended: its length, as the player knows it
 */
public record MusicEndedCommand(
        @NotNull UUID trackId,
        @NotNull @PositiveOrZero @Max(MusicPlaybackCommand.MAX_POSITION_MS) Long positionMs
) {
}
