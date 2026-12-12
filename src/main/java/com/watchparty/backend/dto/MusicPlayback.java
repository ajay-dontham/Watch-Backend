package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.MusicState;

import java.util.UUID;

/**
 * A music room's playback without its queue: what a play, pause, seek or change of song changes.
 * Sent instead of the whole {@link MusicState} with those events, so that a room with a long queue
 * does not send all of it to everyone several times a second while someone drags the seek bar.
 *
 * @param queueVersion the version of the queue this playback goes with: a client holding an older
 *                     queue missed a change to it, and asks for the room again
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MusicPlayback(
        UUID currentTrackId,
        boolean playing,
        long positionMs,
        double playbackRate,
        long updatedAt,
        UUID updatedBy,
        long playbackVersion,
        long queueVersion,
        Long serverTime
) {

    public static MusicPlayback of(MusicState state) {
        return new MusicPlayback(state.currentTrackId(), state.playing(), state.positionMs(), state.playbackRate(),
                state.updatedAt(), state.updatedBy(), state.playbackVersion(), state.queueVersion(),
                state.serverTime());
    }
}
