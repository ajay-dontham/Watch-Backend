package com.watchparty.backend.service;

import com.watchparty.backend.model.TrackProvider;
import com.watchparty.backend.service.MusicLinkResolver.MusicLink;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MusicLinkResolverTest {

    private static final String VIDEO_ID = "dQw4w9WgXcQ";
    private static final String TRACK_ID = "4cOdK2wGLETKBW3PvgPWqT";

    @ParameterizedTest
    @ValueSource(strings = {
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.com/watch?v=dQw4w9WgXcQ&t=42s&si=AbCdEf",
            "https://youtu.be/dQw4w9WgXcQ?si=share",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/embed/dQw4w9WgXcQ",
            "  https://www.youtube.com/watch?v=dQw4w9WgXcQ  ",
    })
    void recognisesEveryFormOfYouTubeLink(String url) {
        MusicLink link = MusicLinkResolver.resolve(url);

        assertThat(link.provider()).isEqualTo(TrackProvider.YOUTUBE);
        assertThat(link.providerId()).isEqualTo(VIDEO_ID);
        assertThat(link.url()).isEqualTo("https://www.youtube.com/watch?v=" + VIDEO_ID);
        assertThat(link.playable()).isTrue();
    }

    @Test
    void keepsYouTubeMusicAsYouTubeMusic() {
        MusicLink link = MusicLinkResolver.resolve("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=RDAMVM&si=x");

        assertThat(link.provider()).isEqualTo(TrackProvider.YOUTUBE_MUSIC);
        assertThat(link.providerId()).isEqualTo(VIDEO_ID);
        assertThat(link.url()).isEqualTo("https://music.youtube.com/watch?v=" + VIDEO_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=0123456789abcdef",
            "https://open.spotify.com/intl-de/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://open.spotify.com/intl-pt-br/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://open.spotify.com/embed/track/4cOdK2wGLETKBW3PvgPWqT?utm_source=oembed",
            "spotify:track:4cOdK2wGLETKBW3PvgPWqT",
    })
    void recognisesSpotifySongs(String url) {
        MusicLink link = MusicLinkResolver.resolve(url);

        assertThat(link.provider()).isEqualTo(TrackProvider.SPOTIFY);
        assertThat(link.providerId()).isEqualTo(TRACK_ID);
        assertThat(link.url()).isEqualTo("https://open.spotify.com/track/" + TRACK_ID);
        assertThat(link.playable()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy",
            "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M",
            "https://open.spotify.com/episode/7makk4oTQel546B0PZlDM5",
    })
    void asksForASingleSpotifySong(String url) {
        assertThatThrownBy(() -> MusicLinkResolver.resolve(url))
                .hasMessage("Paste the link of a single Spotify song, not an album, a playlist or a podcast");
    }

    @ParameterizedTest
    @CsvSource({
            "https://www.jiosaavn.com/song/tum-hi-ho/EToxUyFpcwQ, JIOSAAVN",
            "https://jiosaavn.com/song/x/abc, JIOSAAVN",
            "https://music.apple.com/us/album/never-gonna-give-you-up/1559523357?i=1559523359, APPLE_MUSIC",
    })
    void recognisesProvidersThatCannotBePlayed(String url, TrackProvider provider) {
        MusicLink link = MusicLinkResolver.resolve(url);

        assertThat(link.provider()).isEqualTo(provider);
        assertThat(link.playable()).isFalse();
        assertThat(link.unplayableReason()).contains("can't be played here");
    }

    @ParameterizedTest
    @ValueSource(strings = {"mp3", "M4A", "aac", "wav", "flac", "ogg", "oga", "opus"})
    void acceptsDirectLinksToAudioFiles(String extension) {
        MusicLink link = MusicLinkResolver.resolve("https://cdn.example.com/music/song." + extension + "?token=1");

        assertThat(link.provider()).isEqualTo(TrackProvider.DIRECT_URL);
        assertThat(link.playable()).isTrue();
        assertThat(link.url()).isEqualTo("https://cdn.example.com/music/song." + extension + "?token=1");
    }

    @Test
    void refusesPlainHttpAudioOnASecureSite() {
        assertThatThrownBy(() -> MusicLinkResolver.resolve("http://cdn.example.com/song.mp3"))
                .hasMessageContaining("https://");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "https://www.example.com/some-page|" + MusicLinkResolver.UNSUPPORTED,
            "https://soundcloud.com/artist/song|" + MusicLinkResolver.UNSUPPORTED,
            "https://cdn.example.com/movie.mp4|" + MusicLinkResolver.UNSUPPORTED,
            "javascript:alert(1)|A song link starts with https://",
            "ftp://example.com/song.mp3|A song link starts with https://",
            "not a link at all|" + MusicLinkResolver.NOT_A_LINK,
            "https://cdn.example.com/a/bad%zzname.ogg|" + MusicLinkResolver.NOT_A_LINK,
            "https://user:secret@cdn.example.com/song.mp3|" + MusicLinkResolver.NOT_A_LINK,
            "https://www.youtube.com/channel/UC123|That YouTube link does not point to a song or video",
            "https://open.spotify.com/track/short|That Spotify link does not point to a song",
            "https://spotify.link/AbCdEf|Open that short link first, then copy the full open.spotify.com link of the song",
    })
    void explainsLinksThatAreNotSongs(String url, String message) {
        assertThatThrownBy(() -> MusicLinkResolver.resolve(url)).hasMessage(message);
    }

    @Test
    void refusesEmptyAndOverlongLinks() {
        assertThatThrownBy(() -> MusicLinkResolver.resolve("  ")).hasMessage("Paste the link of a song");
        assertThatThrownBy(() -> MusicLinkResolver.resolve(null)).hasMessage("Paste the link of a song");
        String tooLong = "https://cdn.example.com/" + "a".repeat(MusicLinkResolver.MAX_URL_LENGTH) + ".mp3";
        assertThatThrownBy(() -> MusicLinkResolver.resolve(tooLong)).hasMessage("That link is too long");
    }
}
