package com.watchparty.backend.service;

import com.watchparty.backend.model.MusicTrack;
import com.watchparty.backend.model.TrackProvider;
import com.watchparty.backend.model.TrackSource;
import com.watchparty.backend.service.LyricsProvider.Query;
import com.watchparty.backend.service.LyricsService.Hints;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What is asked for a song's lyrics, and how plain lyrics are kept. */
class LyricsServiceTest {

    private static MusicTrack track(TrackProvider provider, String title, String artist, String album, Long durationMs) {
        return new MusicTrack(UUID.randomUUID(), title, artist, album, null, durationMs,
                new TrackSource(provider, "https://example.com/x", "x"), UUID.randomUUID(), "Asha", Instant.now());
    }

    @Test
    void asksForTheSongAsItIsInTheQueue() {
        MusicTrack song = track(TrackProvider.UPLOAD, "Midnight City", "M83", "Hurry Up, We're Dreaming", 243_400L);

        assertThat(LyricsService.queryFor(song, Hints.NONE))
                .isEqualTo(new Query("Midnight City", "M83", "Hurry Up, We're Dreaming", 243));
    }

    @Test
    void theSongsOwnLengthComesFirstThenThePlayers() {
        MusicTrack known = track(TrackProvider.UPLOAD, "Song", "Artist", null, 200_000L);
        MusicTrack unknown = track(TrackProvider.YOUTUBE_MUSIC, "Song", "Artist", null, null);

        assertThat(LyricsService.queryFor(known, new Hints(150_000L, null, null)).durationSeconds()).isEqualTo(200);
        assertThat(LyricsService.queryFor(unknown, new Hints(150_600L, null, null)).durationSeconds()).isEqualTo(151);
        assertThat(LyricsService.queryFor(unknown, Hints.NONE).durationSeconds()).isNull();
    }

    @Test
    void spotifysPlayerLengthIsNotTrusted() {
        // It may be a 30-second preview's
        MusicTrack spotify = track(TrackProvider.SPOTIFY, "Song", null, null, null);

        assertThat(LyricsService.queryFor(spotify, new Hints(29_700L, null, null)).durationSeconds()).isNull();
    }

    @Test
    void aSpotifySongsVersionAfterTheDashIsNotTakenForItsName() {
        // As Spotify names them; never "Artist - Song"
        MusicTrack remaster = track(TrackProvider.SPOTIFY, "Bohemian Rhapsody - Remastered 2011", null, null, null);
        assertThat(LyricsService.queryFor(remaster, Hints.NONE).title()).isEqualTo("Bohemian Rhapsody");
        assertThat(LyricsService.queryFor(remaster, Hints.NONE).artist()).isNull();

        // A file or video named "Artist - Song" is still read that way (by the provider)
        MusicTrack file = track(TrackProvider.DIRECT_URL, "Queen - Bohemian Rhapsody", null, null, null);
        assertThat(LyricsService.queryFor(file, Hints.NONE).title()).isEqualTo("Queen - Bohemian Rhapsody");

        // A search by another name is taken as it is typed
        assertThat(LyricsService.queryFor(remaster, new Hints(null, "Bohemian Rhapsody - Live", "Queen")).title())
                .isEqualTo("Bohemian Rhapsody - Live");
    }

    @Test
    void lengthsLrclibCannotMatchAreLeftOut() {
        MusicTrack song = track(TrackProvider.DIRECT_URL, "Song", null, null, null);

        assertThat(LyricsService.queryFor(song, new Hints(400L, null, null)).durationSeconds()).isNull();
        assertThat(LyricsService.queryFor(song, new Hints(4_000_000L, null, null)).durationSeconds()).isNull();
        assertThat(LyricsService.queryFor(song, new Hints(-5L, null, null)).durationSeconds()).isNull();
    }

    @Test
    void aSearchByAnotherNameReplacesTitleArtistAndAlbum() {
        MusicTrack song = track(TrackProvider.UPLOAD, "track01", null, "Unknown album", 213_000L);

        assertThat(LyricsService.queryFor(song, new Hints(null, "Never Gonna Give You Up", "Rick Astley")))
                .isEqualTo(new Query("Never Gonna Give You Up", "Rick Astley", null, 213));
        // Only an artist given: the song's own title with it
        assertThat(LyricsService.queryFor(song, new Hints(null, "  ", "Rick Astley")))
                .isEqualTo(new Query("track01", "Rick Astley", null, 213));
    }

    @Test
    void plainLyricsKeepTheirLinesAndLoseControlCharacters() {
        assertThat(LyricsService.plain("Line one\r\nLine\ttwo\u0007\r\n\r\n\r\n\r\nVerse two\n")).isEqualTo(
                "Line one\nLine two \n\nVerse two");
        assertThat(LyricsService.plain("  \n ")).isNull();
        assertThat(LyricsService.plain(null)).isNull();
        assertThat(LyricsService.plain("a".repeat(LyricsService.MAX_PLAIN_LENGTH + 10)))
                .hasSize(LyricsService.MAX_PLAIN_LENGTH);
    }
}
