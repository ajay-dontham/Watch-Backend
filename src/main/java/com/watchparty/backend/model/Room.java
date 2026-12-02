package com.watchparty.backend.model;

import java.time.Instant;
import java.util.UUID;

/**
 * Watch party room metadata, stored in Redis as JSON and never modified after creation.
 * Participants, playback state and chat are stored separately so they can change independently.
 */
public record Room(
        String code,
        String name,
        UUID hostId,
        String hostName,
        Instant createdAt,
        PlaybackControl playbackControl
) {

    public Room {
        if (playbackControl == null) {
            playbackControl = PlaybackControl.EVERYONE;
        }
    }

    /** The host can always control playback; everyone else only if the room allows it. */
    public boolean canControlPlayback(UUID userId) {
        return hostId.equals(userId) || playbackControl == PlaybackControl.EVERYONE;
    }
}
