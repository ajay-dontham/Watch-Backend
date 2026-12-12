package com.watchparty.backend;

import com.watchparty.backend.service.LrclibClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lyrics of the songs in a music room's queue, from a stand-in for LRCLIB (so the tests never
 * depend on the internet): found, timed or not, missing, unreachable, cached, asked once when many
 * listeners open them together, and only for the people in the room. Uses Redis database 3.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=3"
})
class MusicLyricsIntegrationTest extends AbstractRoomIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    // A direct link named "Artist - Song", as files often are
    private static final String SONG = "https://cdn.example.com/music/Rick%20Astley%20-%20Never%20Gonna%20Give%20You%20Up.mp3";
    private static final String SYNCED = "[00:18.80]We're no strangers to love\n[00:22.86]You know the rules and so do I";
    private static final String PLAIN = "We're no strangers to love\nYou know the rules and so do I";

    static class FakeLrclib implements LrclibClient {
        final List<URI> asked = new CopyOnWriteArrayList<>();
        volatile Function<URI, Optional<Answer>> answers;
        volatile long delayMs;

        @Override
        public Optional<Answer> get(URI uri) {
            asked.add(uri);
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return answers.apply(uri);
        }
    }

    @TestConfiguration
    static class FakeProvider {
        @Bean
        @Primary
        FakeLrclib fakeLrclib() {
            return new FakeLrclib();
        }
    }

    @Autowired
    private FakeLrclib lrclib;

    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void forgetLyrics() {
        lrclib.asked.clear();
        lrclib.delayMs = 0;
        lrclib.answers = uri -> found(213);
        var keys = redis.keys("room:*:lyrics");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    private static Optional<LrclibClient.Answer> found(double duration) {
        Map<String, Object> record = new HashMap<>();
        record.put("trackName", "Never Gonna Give You Up");
        record.put("artistName", "Rick Astley");
        record.put("duration", duration);
        record.put("instrumental", false);
        record.put("syncedLyrics", SYNCED);
        record.put("plainLyrics", PLAIN);
        return Optional.of(new LrclibClient.Answer(200, JSON.writeValueAsString(record), null));
    }

    @Test
    void timedLyricsForEveryoneInTheRoomAskedOnce() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);
        String song = addSong(host, code, SONG);

        Map<String, Object> lyrics = lyrics(member, code, song, "?durationMs=213400");

        assertThat(lyrics).containsEntry("status", "SYNCED").containsEntry("source", "LRCLIB")
                .doesNotContainKey("plain");
        assertThat(lines(lyrics)).containsExactly(
                Map.of("timeMs", 18_800, "text", "We're no strangers to love"),
                Map.of("timeMs", 22_860, "text", "You know the rules and so do I"));
        // Only the song went to LRCLIB: its title and artist (from the file's name) and its length
        assertThat(lrclib.asked).hasSize(1);
        assertThat(lrclib.asked.get(0).getRawQuery())
                .isEqualTo("track_name=Never+Gonna+Give+You+Up&artist_name=Rick+Astley&duration=213");

        // The host, a moment later: remembered
        assertThat(lyrics(host, code, song, "?durationMs=213400")).containsEntry("status", "SYNCED");
        assertThat(lrclib.asked).hasSize(1);
    }

    @Test
    void manyListenersOpeningTheLyricsTogetherAskOnce() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String song = addSong(host, code, SONG);
        List<Guest> listeners = new ArrayList<>(List.of(host));
        for (int i = 0; i < 3; i++) { // a full room: four people
            Guest listener = guest("Listener " + i);
            joinRoom(listener.token(), code);
            listeners.add(listener);
        }
        lrclib.delayMs = 500;

        ExecutorService pool = Executors.newFixedThreadPool(listeners.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Map<String, Object>>> answers = new ArrayList<>();
            for (Guest listener : listeners) {
                answers.add(pool.submit(() -> {
                    start.await();
                    return lyrics(listener, code, song, "?durationMs=213000");
                }));
            }
            start.countDown();
            for (Future<Map<String, Object>> answer : answers) {
                assertThat(answer.get()).containsEntry("status", "SYNCED");
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(lrclib.asked).hasSize(1);
    }

    @Test
    void lyricsTimedForAnotherRecordingAreGivenAsWordsOnly() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String song = addSong(host, code, SONG);
        // The signature needs the length to match: nothing; the search has a 4-second longer version
        lrclib.answers = uri -> uri.getPath().endsWith("/search")
                ? Optional.of(new LrclibClient.Answer(200, "[" + found(217.0).get().body() + "]", null))
                : Optional.of(new LrclibClient.Answer(404, null, null));

        Map<String, Object> lyrics = lyrics(host, code, song, "?durationMs=213000");

        assertThat(lyrics).containsEntry("status", "PLAIN").containsEntry("plain", PLAIN)
                .containsEntry("source", "LRCLIB").doesNotContainKey("lines");
    }

    @Test
    void aSongKnownByItsTitleAloneGetsTheLyricsOfTheArtistWhoClearlyHasItAndSaysSo() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        // Named by its title only, and no length sent: as a Spotify link is
        String song = addSong(host, code, "https://cdn.example.com/music/Never%20Gonna%20Give%20You%20Up.mp3");
        String original = found(213).get().body();
        String cover = original.replace("Rick Astley", "Halocene");
        lrclib.answers = uri -> uri.getPath().endsWith("/search")
                ? Optional.of(new LrclibClient.Answer(200, "[" + original + "," + original + "," + cover + "]", null))
                : Optional.of(new LrclibClient.Answer(404, null, null));

        Map<String, Object> lyrics = lyrics(host, code, song, "");

        assertThat(lyrics).containsEntry("status", "SYNCED").containsEntry("matchedArtist", "Rick Astley");
        assertThat(lrclib.asked).hasSize(1);
        assertThat(lrclib.asked.get(0).getRawQuery()).isEqualTo("track_name=Never+Gonna+Give+You+Up");
        // Kept with the room like any song's lyrics, the artist with them
        assertThat(lyrics(host, code, song, "")).containsEntry("matchedArtist", "Rick Astley");
        assertThat(lrclib.asked).hasSize(1);
    }

    @Test
    void noLyricsIsRememberedAndAnUnreachableProviderIsNot() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String song = addSong(host, code, SONG);

        lrclib.answers = uri -> Optional.of(new LrclibClient.Answer(uri.getPath().endsWith("/search") ? 200 : 404,
                "[]", null));
        assertThat(lyrics(host, code, song, "")).containsOnly(Map.entry("status", "NOT_FOUND"));
        int asked = lrclib.asked.size();
        assertThat(lyrics(host, code, song, "")).containsEntry("status", "NOT_FOUND");
        // The answer is the song's: another length sent later asks nothing more (one question per
        // song, however its listeners ask)
        assertThat(lyrics(host, code, song, "?durationMs=100000")).containsEntry("status", "NOT_FOUND");
        assertThat(lyrics(host, code, song, "?durationMs=200000")).containsEntry("status", "NOT_FOUND");
        assertThat(lrclib.asked).hasSize(asked);

        // LRCLIB cannot be reached: not kept, so the next asking tries again
        String other = addSong(host, code, "https://cdn.example.com/music/Rick%20Astley%20-%20Together.mp3");
        lrclib.answers = uri -> Optional.empty();
        assertThat(lyrics(host, code, other, "?durationMs=100000")).containsOnly(Map.entry("status", "UNAVAILABLE"));
        int askedAgain = lrclib.asked.size();
        lrclib.answers = uri -> found(100);
        assertThat(lyrics(host, code, other, "?durationMs=100000")).containsEntry("status", "SYNCED");
        assertThat(lrclib.asked.size()).isGreaterThan(askedAgain);
    }

    @Test
    void aSearchByAnotherNameIsAskedEachTimeAndKeptNowhere() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String song = addSong(host, code, "https://cdn.example.com/music/track02.mp3");
        String search = "?title=Never%20Gonna%20Give%20You%20Up&artist=Rick%20Astley";

        assertThat(lyrics(host, code, song, search)).containsEntry("status", "SYNCED");
        int asked = lrclib.asked.size();
        assertThat(lyrics(host, code, song, search)).containsEntry("status", "SYNCED");

        assertThat(lrclib.asked.size()).isGreaterThan(asked);
        assertThat(redis.hasKey("room:{" + code + "}:lyrics")).isFalse();
        // The song's own lyrics are kept with the room, and expire with it
        assertThat(lyrics(host, code, song, "")).containsKey("status");
        assertThat(redis.getExpire("room:{" + code + "}:lyrics")).isPositive();
    }

    @Test
    void aListenerCanSearchByAnotherTitleOrArtist() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String song = addSong(host, code, "https://cdn.example.com/music/track01.mp3");

        assertThat(lyrics(host, code, song, "?title=Never%20Gonna%20Give%20You%20Up&artist=Rick%20Astley"))
                .containsEntry("status", "SYNCED");
        assertThat(lrclib.asked.get(0).getRawQuery())
                .startsWith("track_name=Never+Gonna+Give+You+Up&artist_name=Rick+Astley");
    }

    @Test
    void onlyForPeopleInTheRoomAndSongsInItsQueue() {
        Guest host = guest("Host");
        Guest stranger = guest("Stranger");
        String code = musicRoom(host);
        String song = addSong(host, code, SONG);

        assertThat(status(stranger.token(), code, song)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(status(null, code, song)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(host.token(), code, "00000000-0000-4000-8000-000000000000")).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(status(host.token(), code, "not-an-id")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(status(host.token(), "ZZZZZZ", song)).isEqualTo(HttpStatus.NOT_FOUND);

        String videoRoom = createRoom(host.token());
        assertThat(status(host.token(), videoRoom, song)).isEqualTo(HttpStatus.CONFLICT);
        assertThat(lrclib.asked).isEmpty();
    }

    // ---- helpers ------------------------------------------------------------------------------

    private String musicRoom(Guest host) {
        return createRoom(host.token(), Map.of("name", "Listening party", "type", "MUSIC"));
    }

    @SuppressWarnings("unchecked")
    private String addSong(Guest who, String code, String url) {
        List<Map<String, Object>> queue = (List<Map<String, Object>>) post("/api/rooms/" + code + "/music/queue",
                who.token(), Map.of("url", url)).get("queue");
        return (String) queue.get(queue.size() - 1).get("id");
    }

    private Map<String, Object> lyrics(Guest who, String code, String trackId, String query) {
        return http.get().uri(URI.create("http://localhost:" + port + "/api/rooms/" + code + "/music/lyrics/"
                        + trackId + query))
                .header("Authorization", "Bearer " + who.token())
                .retrieve()
                .body(new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
    }

    private HttpStatus status(String token, String code, String trackId) {
        return HttpStatus.valueOf(exchange(HttpMethod.GET, "/api/rooms/" + code + "/music/lyrics/" + trackId, token, null)
                .getStatusCode().value());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> lines(Map<String, Object> lyrics) {
        return (List<Map<String, Object>>) lyrics.get("lines");
    }
}
