package com.watchparty.backend.service;

import com.watchparty.backend.config.MusicProperties;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/** What needs neither Redis nor YouTube. The rest is in MusicYouTubeMatchIntegrationTest. */
class YouTubeMatchServiceTest {

    private static final YouTubeClient NEVER_ASKED = uri -> fail("YouTube was asked: " + uri.getPath());

    @ParameterizedTest
    // Neither ' nor " quotes a value here: both are part of titles
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            // As YouTube writes titles; what they say
            "Guns N&#39; Roses - Sweet Child O&#39; Mine | Guns N' Roses - Sweet Child O' Mine",
            "R&amp;B Classics &lt;3 | R&B Classics <3",
            "&quot;Heroes&quot; &gt; everything | \"Heroes\" > everything",
            "Queen &#8211; Bohemian Rhapsody | Queen – Bohemian Rhapsody",
            "&#x41;&#X42;&#x1F3B5; | AB🎵",
            // Once only: what was written as "&lt;" stays "&lt;"
            "&amp;lt;3 | &lt;3",
            // Not entities, or numbers that are no character: as they are
            "Tom &amp Jerry | Tom &amp Jerry",
            "A&nbsp;B | A&nbsp;B",
            "&#xD800; &#x110000; &#99999999; | &#xD800; &#x110000; &#99999999;",
            "No entities here | No entities here",
    })
    void titlesFromYouTubeAreUnescapedOnce(String escaped, String expected) {
        assertThat(YouTubeMatchService.unescapeHtml(escaped)).isEqualTo(expected);
    }

    @Test
    void nothingToUnescapeInNothing() {
        assertThat(YouTubeMatchService.unescapeHtml(null)).isNull();
    }

    @Test
    void withoutAKeyYouTubeIsNeverAsked() {
        // No Redis either: nothing is looked up or counted
        YouTubeMatchService service = new YouTubeMatchService(NEVER_ASKED, null, null, properties(""),
                Clock.systemUTC());

        assertThat(service.forSpotifySong("4u7EnebtmKWzUH433cf5Qv", "Bohemian Rhapsody")).isEmpty();
    }

    @Test
    void aSongWithoutATitleOrAProperIdIsNotSearchedFor() {
        YouTubeMatchService service = new YouTubeMatchService(NEVER_ASKED, null, null, properties("a-key"),
                Clock.systemUTC());

        assertThat(service.forSpotifySong("4u7EnebtmKWzUH433cf5Qv", "  ")).isEmpty();
        assertThat(service.forSpotifySong("4u7EnebtmKWzUH433cf5Qv", null)).isEmpty();
        assertThat(service.forSpotifySong("not-a-spotify-id", "Bohemian Rhapsody")).isEmpty();
        assertThat(service.forSpotifySong(null, "Bohemian Rhapsody")).isEmpty();
    }

    private static MusicProperties properties(String youtubeApiKey) {
        return new MusicProperties(100, Duration.ofSeconds(4), Duration.ofHours(24), 524_288_000L, 2_147_483_648L,
                youtubeApiKey, 90, Duration.ofDays(7));
    }
}
