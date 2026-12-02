package com.watchparty.backend.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class VideoSourceTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtube.com/watch?feature=share&v=dQw4w9WgXcQ&t=42s",
            "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=RDAMVM",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ?si=abc123",
            "https://www.youtube.com/embed/dQw4w9WgXcQ",
            "https://www.youtube.com/shorts/dQw4w9WgXcQ",
            "https://www.youtube.com/live/dQw4w9WgXcQ?feature=share",
            "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
            "HTTPS://WWW.YOUTUBE.COM/watch?v=dQw4w9WgXcQ",
            "  https://youtu.be/dQw4w9WgXcQ  "
    })
    void everyFormOfYouTubeLinkResolvesToTheSameVideo(String link) {
        VideoSource source = VideoSource.fromUrl(link, null);

        assertThat(source.type()).isEqualTo(VideoSourceType.YOUTUBE);
        assertThat(source.videoId()).isEqualTo("dQw4w9WgXcQ");
        assertThat(source.url()).isEqualTo("https://www.youtube.com/watch?v=dQw4w9WgXcQ");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://www.youtube.com/",
            "https://www.youtube.com/feed/trending",
            "https://www.youtube.com/watch",
            "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/watch?list=PL123",
            "https://youtu.be/",
            "https://www.youtube.com/embed/has spaces"
    })
    void youTubeLinksWithoutAVideoAreRejected(String link) {
        assertThatIllegalArgumentException().isThrownBy(() -> VideoSource.fromUrl(link, null));
    }

    @Test
    void otherLinksAreDirectVideoUrlsKeptExactlyAsGiven() {
        String url = "https://cdn.example.com/movies/film%20one.mp4?token=a1b2&quality=original";

        VideoSource source = VideoSource.fromUrl(url, "  Film One  ");

        assertThat(source.type()).isEqualTo(VideoSourceType.DIRECT_URL);
        assertThat(source.url()).isEqualTo(url);
        assertThat(source.videoId()).isNull();
        assertThat(source.title()).isEqualTo("Film One");
    }

    @Test
    void aSiteThatMerelyLooksLikeYouTubeIsNotTreatedAsYouTube() {
        VideoSource source = VideoSource.fromUrl("https://notyoutube.com/watch?v=dQw4w9WgXcQ", null);

        assertThat(source.type()).isEqualTo(VideoSourceType.DIRECT_URL);
    }

    @Test
    void blankTitlesAreDropped() {
        assertThat(VideoSource.fromUrl("https://example.com/a.mp4", "   ").title()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "not a url",
            "example.com/video.mp4",
            "ftp://example.com/video.mp4",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "https:///video.mp4"
    })
    void linksThatBrowsersCannotPlaySafelyAreRejected(String link) {
        assertThatIllegalArgumentException().isThrownBy(() -> VideoSource.fromUrl(link, null));
    }

    @Test
    void missingAndOverlongLinksAreRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> VideoSource.fromUrl(null, null));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> VideoSource.fromUrl("https://example.com/" + "a".repeat(2048), null));
    }
}
