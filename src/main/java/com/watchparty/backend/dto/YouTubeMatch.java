package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A YouTube video of the song a Spotify link names, offered in that link's preview (see
 * {@link TrackPreview}): Spotify plays only a 30-second preview to listeners not signed in to Spotify, YouTube
 * plays the whole song to everyone. The person picks one and adds its {@code url} like any YouTube link.
 * <p>
 * Both addresses are built here from the video id, which was checked to be one: nothing the YouTube
 * API answered is ever used as an address.
 *
 * @param url          the video on YouTube: what {@code POST /api/rooms/{code}/music/queue} takes
 * @param title        the video's title, as YouTube shows it
 * @param channel      who posted it, as an artist (an automatic "Artist - Topic" channel is "Artist");
 *                     absent when YouTube gives none
 * @param durationMs   how long the video is
 * @param thumbnailUrl YouTube's own 320x180 picture of the video
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record YouTubeMatch(
        String videoId,
        String url,
        String title,
        String channel,
        long durationMs,
        String thumbnailUrl
) {

    /** @param videoId a YouTube video id, already checked: 11 letters, digits, '-' or '_' */
    public static YouTubeMatch of(String videoId, String title, String channel, long durationMs) {
        return new YouTubeMatch(videoId, "https://www.youtube.com/watch?v=" + videoId, title, channel, durationMs,
                "https://i.ytimg.com/vi/" + videoId + "/mqdefault.jpg");
    }
}
