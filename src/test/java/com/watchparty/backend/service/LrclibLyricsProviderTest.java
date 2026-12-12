package com.watchparty.backend.service;

import com.watchparty.backend.service.LyricsProvider.Query;
import com.watchparty.backend.service.LyricsProvider.Result;
import com.watchparty.backend.service.LyricsProvider.Status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/** Against a stand-in for LRCLIB that answers like its documented API. */
class LrclibLyricsProviderTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SYNCED = "[00:18.80]We're no strangers to love\n[00:22.86]You know the rules and so do I";
    private static final String PLAIN = "We're no strangers to love\nYou know the rules and so do I";

    /** Answers by path ("/api/get", "/api/search"); remembers what was asked. */
    static class FakeLrclib implements LrclibClient {
        final List<URI> asked = new ArrayList<>();
        Function<URI, Optional<Answer>> answers = uri -> Optional.of(new Answer(404, null, null));

        @Override
        public Optional<Answer> get(URI uri) {
            asked.add(uri);
            return answers.apply(uri);
        }
    }

    private FakeLrclib lrclib;
    private MutableClock clock;
    private LrclibLyricsProvider provider;

    @BeforeEach
    void setUp() {
        lrclib = new FakeLrclib();
        clock = new MutableClock();
        provider = new LrclibLyricsProvider(lrclib, JSON, clock, 1_000);
    }

    private static String record(String title, String artist, double duration, String synced, String plain,
                                 boolean instrumental) {
        Map<String, Object> record = new java.util.HashMap<>();
        record.put("id", 1);
        record.put("trackName", title);
        record.put("artistName", artist);
        record.put("albumName", "Whenever You Need Somebody");
        record.put("duration", duration);
        record.put("instrumental", instrumental);
        record.put("syncedLyrics", synced);
        record.put("plainLyrics", plain);
        return JSON.writeValueAsString(record);
    }

    private static Optional<LrclibClient.Answer> ok(String body) {
        return Optional.of(new LrclibClient.Answer(200, body, null));
    }

    private static Optional<LrclibClient.Answer> status(int status) {
        return Optional.of(new LrclibClient.Answer(status, null, null));
    }

    @Test
    void asksForTheSongBySignatureFirst() {
        lrclib.answers = uri -> ok(record("Never Gonna Give You Up", "Rick Astley", 213, SYNCED, PLAIN, false));

        Result result = provider.find(new Query("Never Gonna Give You Up", "Rick Astley", "Whenever You Need Somebody", 213));

        assertThat(result).isEqualTo(new Result(Status.FOUND, SYNCED, PLAIN, true));
        assertThat(lrclib.asked).hasSize(1);
        assertThat(lrclib.asked.get(0)).hasToString("https://lrclib.net/api/get?track_name=Never+Gonna+Give+You+Up"
                + "&artist_name=Rick+Astley&album_name=Whenever+You+Need+Somebody&duration=213");
    }

    @Test
    void sendsTheSongAsAVideoNamedItCutDown() {
        lrclib.answers = uri -> ok(record("Never Gonna Give You Up", "Rick Astley", 213, SYNCED, PLAIN, false));

        provider.find(new Query("Rick Astley - Never Gonna Give You Up (Official Video)", "Rick Astley", null, null));

        assertThat(lrclib.asked.get(0).getRawQuery())
                .isEqualTo("track_name=Never+Gonna+Give+You+Up&artist_name=Rick+Astley");
    }

    @Test
    void searchesWhenTheSignatureFindsNothingAndTakesTheSameSongClosestInLength() {
        String search = "[" + String.join(",",
                record("Never Gonna Give You Up", "Some Cover Band", 213, SYNCED, PLAIN, false),
                record("Never Gonna Give You Up (Live)", "Rick Astley", 250, SYNCED, PLAIN, false),
                record("Never Gonna Give You Up", "Rick Astley", 230, "[00:01.00]far", "far", false),
                record("Never gonna give you up", "Rick Astley", 214, SYNCED, PLAIN, false)) + "]";
        lrclib.answers = uri -> uri.getPath().endsWith("/search") ? ok(search) : status(404);

        Result result = provider.find(new Query("Never Gonna Give You Up", "Rick Astley", null, 213));

        assertThat(result).isEqualTo(new Result(Status.FOUND, SYNCED, PLAIN, true));
        assertThat(lrclib.asked).extracting(URI::getPath).containsExactly("/api/get", "/api/search");
    }

    @Test
    void lyricsTimedForAnotherLengthAreNotFollowed() {
        // The only version known is 4 seconds longer: its words are right, its times would not be
        String search = "[" + record("Never Gonna Give You Up", "Rick Astley", 217, SYNCED, PLAIN, false) + "]";
        lrclib.answers = uri -> uri.getPath().endsWith("/search") ? ok(search) : status(404);

        Result result = provider.find(new Query("Never Gonna Give You Up", "Rick Astley", null, 213));

        assertThat(result.status()).isEqualTo(Status.FOUND);
        assertThat(result.timedForThisRecording()).isFalse();
        assertThat(result.plain()).isEqualTo(PLAIN);
    }

    @Test
    void anArtistSpelledDifferentlyIsFoundByTitleAndComparedHere() {
        String byTitle = "[" + record("Never Gonna Give You Up", "Rick Astley", 213, SYNCED, PLAIN, false) + "]";
        lrclib.answers = uri -> {
            if (!uri.getPath().endsWith("/search")) {
                return status(404);
            }
            return uri.getQuery().contains("artist_name") ? ok("[]") : ok(byTitle);
        };

        Result result = provider.find(new Query("Never Gonna Give You Up", "RickAstleyVEVO", null, 213));

        assertThat(result.status()).isEqualTo(Status.FOUND);
        assertThat(lrclib.asked).hasSize(3);
        assertThat(lrclib.asked.get(2).getRawQuery()).isEqualTo("track_name=Never+Gonna+Give+You+Up");
    }

    @Test
    void withoutAnArtistOnlyTheSameTitleAndLengthCount() {
        String search = "[" + record("Holiday", "Madonna", 250, SYNCED, PLAIN, false) + "]";
        lrclib.answers = uri -> uri.getPath().endsWith("/search") ? ok(search) : status(404);

        // Never the signature (it needs an artist); a search by title
        assertThat(provider.find(new Query("Holiday", null, null, 251)).status()).isEqualTo(Status.FOUND);
        assertThat(lrclib.asked).extracting(URI::getPath).containsExactly("/api/search");
        // Another length: somebody else's "Holiday"
        assertThat(provider.find(new Query("Holiday", null, null, 61)).status()).isEqualTo(Status.NOT_FOUND);
        // No length either: not even asked, since no answer could be trusted
        int asked = lrclib.asked.size();
        assertThat(provider.find(new Query("Holiday", null, null, null)).status()).isEqualTo(Status.NOT_FOUND);
        assertThat(lrclib.asked).hasSize(asked);
    }

    @Test
    void anInstrumentalSongHasNoWords() {
        lrclib.answers = uri -> ok(record("Flim", "Aphex Twin", 177, null, null, true));

        assertThat(provider.find(new Query("Flim", "Aphex Twin", null, 177)).status()).isEqualTo(Status.INSTRUMENTAL);
    }

    @Test
    void nothingAnywhereIsNotFound() {
        lrclib.answers = uri -> uri.getPath().endsWith("/search") ? ok("[]") : status(404);

        assertThat(provider.find(new Query("Unknown song", "Nobody", null, 100)).status()).isEqualTo(Status.NOT_FOUND);
        assertThat(provider.find(new Query("   ", null, null, 100)).status()).isEqualTo(Status.NOT_FOUND);
    }

    @Test
    void anUnreachableOrBrokenProviderIsUnavailable() {
        lrclib.answers = uri -> Optional.empty();
        assertThat(provider.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.UNAVAILABLE);

        lrclib.answers = uri -> status(503);
        assertThat(provider.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.UNAVAILABLE);

        lrclib.answers = uri -> ok("{not json");
        assertThat(provider.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.UNAVAILABLE);
    }

    @Test
    void whenAskedToWaitItWaits() {
        lrclib.answers = uri -> Optional.of(new LrclibClient.Answer(429, null, 30L));
        assertThat(provider.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.UNAVAILABLE);
        int askedOnce = lrclib.asked.size();

        // Within the 30 seconds: not asked at all
        clock.advance(Duration.ofSeconds(29));
        lrclib.answers = uri -> ok(record("Song", "Artist", 100, SYNCED, PLAIN, false));
        assertThat(provider.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(lrclib.asked).hasSize(askedOnce);

        clock.advance(Duration.ofSeconds(2));
        assertThat(provider.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.FOUND);
    }

    @Test
    void theServerAsksAtMostSoOftenAMinuteWhoeverAsks() {
        LrclibLyricsProvider limited = new LrclibLyricsProvider(lrclib, JSON, clock, 3);
        lrclib.answers = uri -> ok(record("Song", "Artist", 100, SYNCED, PLAIN, false));

        for (int i = 0; i < 3; i++) {
            assertThat(limited.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.FOUND);
        }
        // The fourth in the same minute: not sent at all
        assertThat(limited.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(lrclib.asked).hasSize(3);

        clock.advance(Duration.ofSeconds(61));
        assertThat(limited.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.FOUND);
    }

    @Test
    void aWaitWithoutAReasonableLengthIsBounded() {
        lrclib.answers = uri -> Optional.of(new LrclibClient.Answer(429, null, 86_400L));
        provider.find(new Query("Song", "Artist", null, 100));

        clock.advance(LrclibLyricsProvider.LONGEST_PAUSE.plusSeconds(1));
        lrclib.answers = uri -> ok(record("Song", "Artist", 100, SYNCED, PLAIN, false));
        assertThat(provider.find(new Query("Song", "Artist", null, 100)).status()).isEqualTo(Status.FOUND);
    }

    /** A clock the test moves on. */
    static class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-12T10:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
