package com.watchparty.backend.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

/**
 * A song in a music room's queue. Its details come from the provider's official metadata
 * (oEmbed) when it was added, or from the file; any of them may be missing.
 *
 * @param durationMs the length when known when it was added; players report the real one
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MusicTrack(
        UUID id,
        String title,
        String artist,
        String album,
        String artworkUrl,
        Long durationMs,
        TrackSource source,
        UUID addedBy,
        String addedByName,
        Instant addedAt
) {
}
