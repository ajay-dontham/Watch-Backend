package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.TrackProvider;

import java.util.List;

/**
 * What a pasted link is, before it is added: the song, where it comes from, and whether it can be
 * played here (and why not, when it cannot).
 *
 * @param url            the canonical link (also what an "open in ..." button should open)
 * @param reason         when {@code playable} is false: why, in words for the person
 * @param youtubeMatches Spotify songs, when the server has a YouTube key: up to 3 YouTube videos of the
 *                       same song, which play in full for everyone (Spotify's player plays a 30-second
 *                       preview to listeners not signed in to Spotify). Absent when there are none, and for
 *                       every other kind of link
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TrackPreview(
        TrackProvider provider,
        String url,
        boolean playable,
        String reason,
        String title,
        String artist,
        String artworkUrl,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<YouTubeMatch> youtubeMatches
) {
}
