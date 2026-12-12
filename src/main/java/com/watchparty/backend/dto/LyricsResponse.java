package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * The lyrics of a song in a music room's queue.
 * <ul>
 *   <li>{@code SYNCED}: {@code lines}, each with the moment it is sung (ms from the song's start)</li>
 *   <li>{@code PLAIN}: {@code plain}, the words without times (never to be shown as if timed)</li>
 *   <li>{@code INSTRUMENTAL}: the song has no words</li>
 *   <li>{@code NOT_FOUND}: no lyrics are known for it</li>
 *   <li>{@code UNAVAILABLE}: the lyrics provider could not be asked just now; try again later</li>
 * </ul>
 *
 * @param source        who provided the lyrics, to credit them (absent when there are none)
 * @param matchedArtist present when the song gave only its title (a Spotify link) and the lyrics
 *                      are those of this artist's song of that title: a match by title, to say so
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LyricsResponse(Status status, List<Line> lines, String plain, String source, String matchedArtist) {

    public enum Status { SYNCED, PLAIN, INSTRUMENTAL, NOT_FOUND, UNAVAILABLE }

    public record Line(long timeMs, String text) {
    }

    public LyricsResponse(Status status, List<Line> lines, String plain, String source) {
        this(status, lines, plain, source, null);
    }

    public static LyricsResponse of(Status status) {
        return new LyricsResponse(status, null, null, null);
    }
}
