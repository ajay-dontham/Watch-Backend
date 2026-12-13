package com.watchparty.backend;

import com.watchparty.backend.service.OEmbedClient;
import com.watchparty.backend.service.YouTubeClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Spotify link's preview offers the same song on YouTube, where it plays in full for everyone. YouTube's
 * Data API and Spotify's oEmbed are replaced by stand-ins, so the tests never depend on the internet nor
 * spend a real quota; a clock the tests move stands for YouTube's quota day. Searched once per song,
 * within a daily budget, and never with the key in sight of a listener.
 * <p>
 * Uses Redis database 8, with WatchPartyBackendApplicationTests: all 16 are taken, and neither opens a
 * WebSocket (one context's background jobs would take another's connection records for stale ones).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=8",
        "app.music.youtube-api-key=" + MusicYouTubeMatchIntegrationTest.KEY,
        "app.music.youtube-searches-per-day=10"
})
class MusicYouTubeMatchIntegrationTest extends AbstractRoomIntegrationTest {

    static final String KEY = "test-key";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String BOHEMIAN_ID = "4u7EnebtmKWzUH433cf5Qv";
    private static final String BOHEMIAN = "https://open.spotify.com/track/" + BOHEMIAN_ID + "?si=shared";
    /** Noon in California on 13 December 2026: YouTube's quota day is the 13th (midnight there is 08:00 UTC). */
    private static final Instant NOON_PACIFIC = Instant.parse("2026-12-13T20:00:00Z");
    private static final String TODAYS_SEARCHES = "music:youtube-searches:2026-12-13";

    /** Answers like the YouTube Data API's search.list and videos.list (v3). */
    static class FakeYouTube implements YouTubeClient {
        final List<URI> asked = new CopyOnWriteArrayList<>();
        /** What a search finds: search.list items. */
        volatile List<Map<String, Object>> found = List.of();
        /** Each video's details: videos.list items, by video id. */
        final Map<String, Map<String, Object>> videos = new ConcurrentHashMap<>();
        /** When set, answers every request instead. */
        volatile Function<URI, Optional<Answer>> instead;

        @Override
        public Optional<Answer> get(URI uri) {
            asked.add(uri);
            return instead != null ? instead.apply(uri) : answer(uri);
        }

        Optional<Answer> answer(URI uri) {
            if (uri.getPath().equals("/youtube/v3/search")) {
                return ok(Map.of("kind", "youtube#searchListResponse", "items", found));
            }
            if (uri.getPath().equals("/youtube/v3/videos")) {
                List<Map<String, Object>> items = Arrays.stream(parameter(uri, "id").split(","))
                        .map(videos::get).filter(Objects::nonNull).toList();
                return ok(Map.of("kind", "youtube#videoListResponse", "items", items));
            }
            return Optional.of(new Answer(404, "{}"));
        }

        private static Optional<Answer> ok(Object body) {
            return Optional.of(new Answer(200, JSON.writeValueAsString(body)));
        }
    }

    /** Spotify's oEmbed (title and cover only, as measured on 8 December 2026), and YouTube's for added videos. */
    static class FakeOEmbed implements OEmbedClient {
        final Map<String, String> spotifyTitles = new ConcurrentHashMap<>();

        @Override
        public Optional<Answer> fetch(URI endpoint) {
            if (endpoint.getHost().equals("www.youtube.com")) {
                return Optional.of(new Answer(200, "Bohemian Rhapsody", "Queen Official",
                        "https://i.ytimg.com/vi/fJ9rUzIMcZQ/hqdefault.jpg"));
            }
            // A song not named here: Spotify cannot be reached
            return spotifyTitles.entrySet().stream()
                    .filter(song -> endpoint.toString().contains(song.getKey()))
                    .findFirst()
                    .map(song -> new Answer(200, song.getValue(), null, "https://i.scdn.co/image/ab67616d0000b273"));
        }
    }

    /** A clock the tests move. */
    static class MovingClock extends Clock {
        volatile Instant now = NOON_PACIFIC;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @TestConfiguration
    static class StandIns {
        @Bean
        @Primary
        FakeYouTube fakeYouTube() {
            return new FakeYouTube();
        }

        @Bean
        @Primary
        FakeOEmbed fakeOEmbed() {
            return new FakeOEmbed();
        }

        @Bean
        MovingClock movingClock() {
            return new MovingClock();
        }
    }

    @Autowired
    private FakeYouTube youTube;

    @Autowired
    private FakeOEmbed oEmbed;

    @Autowired
    private MovingClock clock;

    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void startFromNothingFound() {
        youTube.asked.clear();
        youTube.found = List.of();
        youTube.videos.clear();
        youTube.instead = null;
        oEmbed.spotifyTitles.clear();
        oEmbed.spotifyTitles.put(BOHEMIAN_ID, "Bohemian Rhapsody - Remastered 2011");
        clock.now = NOON_PACIFIC;
        // Matches, the day's count of searches, and songs' details from oEmbed
        Set<String> keys = redis.keys("music:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @Test
    void aSpotifySongComesWithTheSameSongOnYouTube() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        // More than the 5 YouTube answers, to show every case in one search
        youTube.found = List.of(
                found("fJ9rUzIMcZQ", "Queen &#8211; Bohemian Rhapsody (Official Video Remastered)", "Queen Official"),
                found("live0000001", "Bohemian Rhapsody, live now", "Queen Fans", "live"),
                found("bad id!", "Bohemian Rhapsody", "Somebody"),
                found("clip0000001", "Bohemian Rhapsody #shorts", "Clips"),
                found("loop0000001", "Bohemian Rhapsody (1 hour)", "Loops"),
                found("noEmbed0001", "Bohemian Rhapsody", "A label"),
                found("topic000001", "Bohemian Rhapsody (Remastered 2011)", "Queen - Topic"),
                found("wembley0001", "Bohemian Rhapsody (Live at Wembley &#39;86)", "Rock &amp; Roll Classics"));
        video("fJ9rUzIMcZQ", "PT5M59S", true);
        video("clip0000001", "PT45S", true);
        video("loop0000001", "PT1H0M5S", true);
        video("noEmbed0001", "PT5M55S", false);
        video("topic000001", "PT5M55S", true);
        video("wembley0001", "PT6M2S", true);

        Map<String, Object> preview = preview(host, code, BOHEMIAN);

        assertThat(preview).containsEntry("provider", "SPOTIFY").containsEntry("playable", true)
                .containsEntry("title", "Bohemian Rhapsody - Remastered 2011");
        // Not too short, too long, live, refused to other sites or no video at all; in YouTube's order
        assertThat(matches(preview)).containsExactly(
                Map.of("videoId", "fJ9rUzIMcZQ", "url", "https://www.youtube.com/watch?v=fJ9rUzIMcZQ",
                        "title", "Queen \u2013 Bohemian Rhapsody (Official Video Remastered)",
                        "channel", "Queen Official", "durationMs", 359_000,
                        "thumbnailUrl", "https://i.ytimg.com/vi/fJ9rUzIMcZQ/mqdefault.jpg"),
                Map.of("videoId", "topic000001", "url", "https://www.youtube.com/watch?v=topic000001",
                        "title", "Bohemian Rhapsody (Remastered 2011)",
                        "channel", "Queen", "durationMs", 355_000,
                        "thumbnailUrl", "https://i.ytimg.com/vi/topic000001/mqdefault.jpg"),
                Map.of("videoId", "wembley0001", "url", "https://www.youtube.com/watch?v=wembley0001",
                        "title", "Bohemian Rhapsody (Live at Wembley '86)",
                        "channel", "Rock & Roll Classics", "durationMs", 362_000,
                        "thumbnailUrl", "https://i.ytimg.com/vi/wembley0001/mqdefault.jpg"));

        // One search for the song, without the version Spotify names after the dash, then one request for
        // the details of what could be played
        assertThat(youTube.asked).hasSize(2);
        URI search = youTube.asked.get(0);
        assertThat(search.getScheme() + "://" + search.getHost() + search.getPath())
                .isEqualTo("https://www.googleapis.com/youtube/v3/search");
        assertThat(search.getRawQuery()).isEqualTo("part=snippet&type=video&videoCategoryId=10&videoEmbeddable=true"
                + "&maxResults=5&q=Bohemian+Rhapsody&key=test-key");
        URI details = youTube.asked.get(1);
        assertThat(details.getHost() + details.getPath()).isEqualTo("www.googleapis.com/youtube/v3/videos");
        assertThat(details.getRawQuery()).isEqualTo("part=contentDetails,status"
                + "&id=fJ9rUzIMcZQ,clip0000001,loop0000001,noEmbed0001,topic000001,wembley0001&key=test-key");

        // Kept for a week
        assertThat(redis.getExpire("music:youtube:" + BOHEMIAN_ID))
                .isBetween(Duration.ofDays(7).minusMinutes(1).toSeconds(), Duration.ofDays(7).toSeconds());

        // The one picked is added like any YouTube link
        Map<String, Object> state = post("/api/rooms/" + code + "/music/queue", host.token(),
                Map.of("url", matches(preview).get(0).get("url")));
        assertThat(source(queue(state).get(0))).containsEntry("provider", "YOUTUBE")
                .containsEntry("providerId", "fJ9rUzIMcZQ");
    }

    @Test
    void atMostThreeVideosAreOfferedInYouTubesOrder() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        List<String> ids = List.of("first000001", "second00001", "third000001", "fourth00001", "fifth000001");
        youTube.found = ids.stream().map(id -> found(id, "Bohemian Rhapsody " + id, "Channel " + id)).toList();
        ids.forEach(id -> video(id, "PT3M33S", true));

        List<Map<String, Object>> matches = matches(preview(host, code, BOHEMIAN));

        assertThat(matches).extracting(match -> match.get("videoId"))
                .containsExactly("first000001", "second00001", "third000001");
    }

    @Test
    void aSongIsSearchedForOnceForEveryoneInEveryRoom() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);
        Guest otherHost = guest("Other host");
        String otherRoom = musicRoom(otherHost);
        youTube.found = List.of(found("fJ9rUzIMcZQ", "Bohemian Rhapsody", "Queen Official"));
        video("fJ9rUzIMcZQ", "PT5M59S", true);

        List<Map<String, Object>> first = matches(preview(host, code, BOHEMIAN));
        List<Map<String, Object>> again = matches(preview(member, code, BOHEMIAN));
        // The same song, as a Spotify URI, in another room
        List<Map<String, Object>> elsewhere = matches(preview(otherHost, otherRoom, "spotify:track:" + BOHEMIAN_ID));

        assertThat(first).hasSize(1);
        assertThat(again).isEqualTo(first);
        assertThat(elsewhere).isEqualTo(first);
        assertThat(youTube.asked).hasSize(2); // one search, one request for details
        assertThat(redis.opsForValue().get(TODAYS_SEARCHES)).isEqualTo("1");
    }

    @Test
    void aSongNotFoundOnYouTubeIsRememberedForAFewHours() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String nowhere = spotifySong("A song nobody uploaded");
        String onlyClips = spotifySong("A song with clips only");

        // Nothing at all: no details to ask for
        assertThat(preview(host, code, nowhere)).doesNotContainKey("youtubeMatches");
        assertThat(youTube.asked).hasSize(1);
        // Only a clip too short to be the song
        youTube.found = List.of(found("clip0000001", "A song with clips only #shorts", "Clips"));
        video("clip0000001", "PT30S", true);
        assertThat(preview(host, code, onlyClips)).doesNotContainKey("youtubeMatches");
        assertThat(youTube.asked).hasSize(3);

        // Asked again: YouTube is not
        assertThat(preview(host, code, nowhere)).doesNotContainKey("youtubeMatches");
        assertThat(preview(host, code, onlyClips)).doesNotContainKey("youtubeMatches");
        assertThat(youTube.asked).hasSize(3);
        assertThat(redis.getExpire("music:youtube:" + spotifyId(nowhere)))
                .isBetween(Duration.ofHours(6).minusMinutes(1).toSeconds(), Duration.ofHours(6).toSeconds());
    }

    @Test
    void aSearchThatFailedIsNotRememberedSoTheNextPreviewTriesAgain() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        youTube.found = List.of(found("fJ9rUzIMcZQ", "Bohemian Rhapsody", "Queen Official"));
        video("fJ9rUzIMcZQ", "PT5M59S", true);
        String remembered = "music:youtube:" + BOHEMIAN_ID;

        youTube.instead = uri -> Optional.empty(); // not reached, or too slow
        assertThat(preview(host, code, BOHEMIAN)).doesNotContainKey("youtubeMatches");
        youTube.instead = uri -> Optional.of(new YouTubeClient.Answer(500, "{}"));
        assertThat(preview(host, code, BOHEMIAN)).doesNotContainKey("youtubeMatches");
        youTube.instead = uri -> Optional.of(new YouTubeClient.Answer(200, "<html>Not what the API answers</html>"));
        assertThat(preview(host, code, BOHEMIAN)).doesNotContainKey("youtubeMatches");
        // Found, but its details could not be asked for
        youTube.instead = uri -> uri.getPath().endsWith("/videos") ? Optional.empty() : youTube.answer(uri);
        assertThat(preview(host, code, BOHEMIAN)).doesNotContainKey("youtubeMatches");
        assertThat(redis.hasKey(remembered)).isFalse();
        assertThat(youTube.asked).hasSize(5);

        youTube.instead = null;
        assertThat(matches(preview(host, code, BOHEMIAN))).hasSize(1);
        assertThat(youTube.asked).hasSize(7);
        assertThat(redis.hasKey(remembered)).isTrue();
    }

    @Test
    void noMoreSearchesInADayThanTheBudget() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        youTube.found = List.of(found("fJ9rUzIMcZQ", "Bohemian Rhapsody", "Queen Official"));
        video("fJ9rUzIMcZQ", "PT5M59S", true);

        assertThat(matches(preview(host, code, BOHEMIAN))).hasSize(1);
        assertThat(redis.opsForValue().get(TODAYS_SEARCHES)).isEqualTo("1");
        assertThat(redis.getExpire(TODAYS_SEARCHES)).isBetween(Duration.ofDays(1).toSeconds(), Duration.ofDays(2).toSeconds());

        // The day's 10 searches are made
        redis.opsForValue().set(TODAYS_SEARCHES, "10");
        String another = spotifySong("Midnight City");
        assertThat(preview(host, code, another)).doesNotContainKey("youtubeMatches");
        assertThat(youTube.asked).hasSize(2);
        // What was found before is still offered
        assertThat(matches(preview(host, code, BOHEMIAN))).hasSize(1);
        assertThat(youTube.asked).hasSize(2);

        // The next day
        clock.now = NOON_PACIFIC.plus(Duration.ofDays(1));
        assertThat(matches(preview(host, code, another))).hasSize(1);
        assertThat(youTube.asked).hasSize(4);
    }

    @Test
    void aRefusalFromYouTubeEndsTheDaysSearchesUntilMidnightInCalifornia() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        youTube.found = List.of(found("fJ9rUzIMcZQ", "Bohemian Rhapsody", "Queen Official"));
        video("fJ9rUzIMcZQ", "PT5M59S", true);
        String another = spotifySong("Midnight City");
        // As YouTube answers once a project's quota for the day is used up
        youTube.instead = uri -> Optional.of(new YouTubeClient.Answer(403, """
                {"error": {"code": 403, "message": "The request cannot be completed because you have exceeded your \
                <a href=\\"/youtube/v3/getting-started#quota\\">quota</a>.", "errors": [{"message": "The request \
                cannot be completed because you have exceeded your quota.", "domain": "youtube.quota", \
                "reason": "quotaExceeded"}]}}"""));

        assertThat(preview(host, code, BOHEMIAN)).doesNotContainKey("youtubeMatches");
        assertThat(redis.opsForValue().get(TODAYS_SEARCHES)).isEqualTo("10");
        youTube.instead = null;
        assertThat(preview(host, code, another)).doesNotContainKey("youtubeMatches");
        assertThat(preview(host, code, BOHEMIAN)).doesNotContainKey("youtubeMatches"); // not remembered as "none"
        assertThat(youTube.asked).hasSize(1);

        // 23:59 in California: still the same day
        clock.now = Instant.parse("2026-12-14T07:59:00Z");
        assertThat(preview(host, code, another)).doesNotContainKey("youtubeMatches");
        assertThat(youTube.asked).hasSize(1);
        // Midnight there: the quota starts again
        clock.now = Instant.parse("2026-12-14T08:00:00Z");
        assertThat(matches(preview(host, code, another))).hasSize(1);
        assertThat(youTube.asked).hasSize(3);
    }

    @Test
    void onlySpotifySongsThatSpotifyNamedAreLookedUp() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        youTube.found = List.of(found("fJ9rUzIMcZQ", "Bohemian Rhapsody", "Queen Official"));
        video("fJ9rUzIMcZQ", "PT5M59S", true);

        assertThat(preview(host, code, "https://www.youtube.com/watch?v=fJ9rUzIMcZQ"))
                .containsEntry("provider", "YOUTUBE").doesNotContainKey("youtubeMatches");
        assertThat(preview(host, code, "https://music.youtube.com/watch?v=fJ9rUzIMcZQ"))
                .containsEntry("provider", "YOUTUBE_MUSIC").doesNotContainKey("youtubeMatches");
        assertThat(preview(host, code, "https://cdn.example.com/music/Bohemian%20Rhapsody.mp3"))
                .containsEntry("provider", "DIRECT_URL").doesNotContainKey("youtubeMatches");
        assertThat(preview(host, code, "https://www.jiosaavn.com/song/bohemian-rhapsody/RgdTBzZeT1Q"))
                .containsEntry("playable", false).doesNotContainKey("youtubeMatches");
        // Spotify could not be asked: its stand-in title "Spotify song" is no song to search for
        assertThat(preview(host, code, "https://open.spotify.com/track/" + randomSpotifyId()))
                .containsEntry("title", "Spotify song").doesNotContainKey("youtubeMatches");

        assertThat(youTube.asked).isEmpty();
    }

    // ---- Helpers ----------------------------------------------------------------------------

    private String musicRoom(Guest host) {
        return createRoom(host.token(), Map.of("name", "Listening party", "type", "MUSIC"));
    }

    /** A Spotify song of its own for a test, which Spotify names {@code title}. */
    private String spotifySong(String title) {
        String id = randomSpotifyId();
        oEmbed.spotifyTitles.put(id, title);
        return "https://open.spotify.com/track/" + id;
    }

    private static String randomSpotifyId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 22);
    }

    private static String spotifyId(String link) {
        return link.substring(link.lastIndexOf('/') + 1);
    }

    /** The preview of a link, whose body must never carry the server's YouTube key. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> preview(Guest who, String code, String url) {
        String body = http.post().uri("/api/rooms/" + code + "/music/resolve")
                .header("Authorization", "Bearer " + who.token())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("url", url))
                .retrieve()
                .body(String.class);
        assertThat(body).as("the key is the server's alone").doesNotContain(KEY);
        return JSON.readValue(body, Map.class);
    }

    private static Map<String, Object> found(String videoId, String title, String channel) {
        return found(videoId, title, channel, "none");
    }

    private static Map<String, Object> found(String videoId, String title, String channel, String live) {
        return Map.of("kind", "youtube#searchResult",
                "id", Map.of("kind", "youtube#video", "videoId", videoId),
                "snippet", Map.of("title", title, "channelTitle", channel, "liveBroadcastContent", live));
    }

    private void video(String videoId, String duration, boolean embeddable) {
        youTube.videos.put(videoId, Map.of("kind", "youtube#video", "id", videoId,
                "contentDetails", Map.of("duration", duration),
                "status", Map.of("embeddable", embeddable)));
    }

    private static String parameter(URI uri, String name) {
        for (String pair : uri.getRawQuery().split("&")) {
            if (pair.startsWith(name + "=")) {
                return URLDecoder.decode(pair.substring(name.length() + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> matches(Map<String, Object> preview) {
        assertThat(preview).containsKey("youtubeMatches");
        return (List<Map<String, Object>>) preview.get("youtubeMatches");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> queue(Map<String, Object> music) {
        return (List<Map<String, Object>>) music.get("queue");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> source(Map<String, Object> track) {
        return (Map<String, Object>) track.get("source");
    }
}
