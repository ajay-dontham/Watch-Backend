package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.RoomType;
import com.watchparty.backend.model.TrackProvider;

/**
 * Which room a code opens, shown before joining it ("You're joining Sunday chill · Neon Tide is
 * playing · 3 listening"). Answered without a token, so it holds only what anyone about to join may
 * see: no one but the host is named, and there are no ids and no addresses of uploaded files.
 *
 * @param hostName         the host's display name
 * @param participantCount how many people are in the room, the host included
 * @param nowPlaying       what the room is on; null when nothing is
 */
public record RoomPreview(
        String code,
        String name,
        RoomType type,
        String hostName,
        int participantCount,
        int maxParticipants,
        NowPlaying nowPlaying
) {

    /**
     * A music room's current song ({@code title}, and {@code artist}, {@code artworkUrl} when known, and
     * {@code provider}), or a video room's current video ({@code title} only).
     *
     * @param artworkUrl only from the providers' own image hosts
     * @param provider   where the song plays from: YOUTUBE, YOUTUBE_MUSIC, SPOTIFY, DIRECT_URL or UPLOAD
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NowPlaying(String title, String artist, String artworkUrl, TrackProvider provider) {
    }
}
