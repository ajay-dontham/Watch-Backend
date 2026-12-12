package com.watchparty.backend.model;

import java.time.Instant;
import java.util.UUID;

/**
 * Watch party room metadata, stored in Redis as JSON and never modified after creation.
 * Participants, playback state and chat are stored separately so they can change independently.
 *
 * @param type         VIDEO or MUSIC. Rooms stored before room types existed have none: they are VIDEO rooms
 * @param queueControl MUSIC rooms: who may add songs to the queue (the host always may). Not given
 *                     (a room stored before this setting, or a client that does not know it): the
 *                     same as {@code playbackControl}, as it used to be. Always null in VIDEO rooms
 */
public record Room(
        String code,
        String name,
        UUID hostId,
        String hostName,
        Instant createdAt,
        PlaybackControl playbackControl,
        RoomType type,
        PlaybackControl queueControl
) {

    public Room {
        if (playbackControl == null) {
            playbackControl = PlaybackControl.EVERYONE;
        }
        if (type == null) {
            type = RoomType.VIDEO;
        }
        if (type != RoomType.MUSIC) {
            queueControl = null;
        } else if (queueControl == null) {
            queueControl = playbackControl;
        }
    }

    public boolean isHost(UUID userId) {
        return hostId.equals(userId);
    }

    /** The host can always control playback; everyone else only if the room allows it. */
    public boolean canControlPlayback(UUID userId) {
        return isHost(userId) || playbackControl == PlaybackControl.EVERYONE;
    }

    /** A music room's host can always add songs; everyone else only if the room allows it. */
    public boolean canAddSongs(UUID userId) {
        return isHost(userId) || queueControl == PlaybackControl.EVERYONE;
    }
}
