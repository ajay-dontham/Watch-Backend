package com.watchparty.backend.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.UUID;

/**
 * The authoritative playback state of a room. Every message carries the complete state, so a
 * client that missed one simply applies the next. All times are server epoch milliseconds.
 * <p>
 * Where the video should be right now:
 * {@code positionMs + (playing ? (serverNow - updatedAt) * playbackRate : 0)}.
 *
 * @param source     the selected video; absent until someone picks one
 * @param positionMs position in the video at the moment {@code updatedAt}
 * @param updatedAt  when the state last changed
 * @param updatedBy  who changed it
 * @param version    increases by one on every change; ignore states older than the one already applied
 * @param serverTime when this message was produced
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record PlaybackState(
        VideoSource source,
        boolean playing,
        long positionMs,
        double playbackRate,
        long updatedAt,
        UUID updatedBy,
        long version,
        long serverTime
) {

    public static PlaybackState noVideo(long serverTime) {
        return new PlaybackState(null, false, 0, 1.0, 0, null, 0, serverTime);
    }
}
