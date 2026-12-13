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
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.stomp.StompSession;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A music room's queue: songs added from links, with their details from the providers' metadata
 * endpoints (replaced here by a stand-in, so the tests never depend on the internet), broadcast to
 * the room, refused when they cannot be played, and gone with the room. Uses Redis database 6.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=6",
        "app.music.max-queue-size=6"
})
class MusicQueueIntegrationTest extends AbstractRoomIntegrationTest {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };
    private static final String YOUTUBE_MUSIC = "https://music.youtube.com/watch?v=dQw4w9WgXcQ&si=shared";
    private static final String SPOTIFY = "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=abc";

    /** Answers like YouTube's and Spotify's oEmbed endpoints, as measured on 8 December 2026. */
    static class FakeOEmbed implements OEmbedClient {
        final List<URI> asked = new CopyOnWriteArrayList<>();

        @Override
        public Optional<Answer> fetch(URI endpoint) {
            asked.add(endpoint);
            String text = endpoint.toString();
            if (text.contains("NOTEXIST000")) {
                return Optional.of(new Answer(404, null, null, null));
            }
            if (text.contains("BLOCKED0000")) {
                return Optional.of(new Answer(401, null, null, null));
            }
            if (text.contains("DOWN0000000")) {
                return Optional.empty(); // not reachable, or too slow
            }
            if (endpoint.getHost().equals("www.youtube.com")) {
                return Optional.of(new Answer(200, "Never Gonna Give You Up", "Rick Astley - Topic",
                        "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"));
            }
            if (endpoint.getHost().equals("open.spotify.com")) {
                return Optional.of(new Answer(200, "Never Gonna Give You Up", null,
                        "https://image-cdn-ak.spotifycdn.com/image/ab67616d00001e02baf89eb11ec7c657805d2da0"));
            }
            return Optional.of(new Answer(500, null, null, null));
        }
    }

    /** YouTube's Data API, which this server has no key for here (see the tests' settings): never asked. */
    static class UnusedYouTube implements YouTubeClient {
        final List<URI> asked = new CopyOnWriteArrayList<>();

        @Override
        public Optional<Answer> get(URI uri) {
            asked.add(uri);
            return Optional.empty();
        }
    }

    @TestConfiguration
    static class FakeProviders {
        @Bean
        @Primary
        FakeOEmbed fakeOEmbed() {
            return new FakeOEmbed();
        }

        @Bean
        @Primary
        UnusedYouTube unusedYouTube() {
            return new UnusedYouTube();
        }
    }

    @Autowired
    private FakeOEmbed oEmbed;

    @Autowired
    private UnusedYouTube youTube;

    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void forgetProviderAnswers() {
        oEmbed.asked.clear();
        var keys = redis.keys("music:meta:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @Test
    void theFirstSongBecomesTheRoomsSongAndEveryoneIsTold() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(memberSession, musicTopic(code));

        Map<String, Object> state = post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", YOUTUBE_MUSIC));

        Map<String, Object> track = queue(state).get(0);
        assertThat(track)
                .containsEntry("title", "Never Gonna Give You Up")
                .containsEntry("artist", "Rick Astley") // YouTube's "- Topic" channel suffix is not part of the name
                .containsEntry("artworkUrl", "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")
                .containsEntry("addedBy", host.id())
                .containsEntry("addedByName", "Host")
                .containsKey("addedAt");
        assertThat(source(track))
                .containsEntry("provider", "YOUTUBE_MUSIC")
                .containsEntry("providerId", "dQw4w9WgXcQ")
                .containsEntry("url", "https://music.youtube.com/watch?v=dQw4w9WgXcQ");
        assertThat(state).containsEntry("currentTrackId", track.get("id")).containsEntry("playing", false);
        assertThat(number(state, "positionMs")).isZero();
        assertThat(number(state, "queueVersion")).isEqualTo(1);
        assertThat(number(state, "playbackVersion")).isEqualTo(1);

        Map<String, Object> event = await(updates);
        assertThat(event).containsEntry("type", "MUSIC_TRACK_CHANGED").containsEntry("actorId", host.id());
        assertThat(queue(music(event))).hasSize(1);

        // The room's details carry the same music, for whoever joins or reconnects
        Map<String, Object> details = getRoom(member.token(), code);
        assertThat(queue(music(details))).extracting(t -> t.get("id")).containsExactly(track.get("id"));
        assertThat(music(details)).containsKey("serverTime");
    }

    @Test
    void laterSongsJoinTheEndAndTheRoomStaysOnItsSong() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        StompSession session = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(session, musicTopic(code));

        Map<String, Object> first = post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", YOUTUBE_MUSIC));
        Map<String, Object> second = post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", SPOTIFY));

        assertThat(queue(second)).extracting(t -> source(t).get("provider")).containsExactly("YOUTUBE_MUSIC", "SPOTIFY");
        Map<String, Object> spotify = queue(second).get(1);
        // Spotify's oEmbed has no artist: none is made up
        assertThat(spotify).containsEntry("title", "Never Gonna Give You Up").doesNotContainKey("artist")
                .containsEntry("artworkUrl",
                        "https://image-cdn-ak.spotifycdn.com/image/ab67616d00001e02baf89eb11ec7c657805d2da0");
        assertThat(second.get("currentTrackId")).isEqualTo(first.get("currentTrackId"));
        assertThat(number(second, "queueVersion")).isEqualTo(2);
        assertThat(number(second, "playbackVersion")).isEqualTo(1); // the song playing did not change

        assertThat(awaitEvent(updates, "MUSIC_TRACK_CHANGED")).isNotNull();
        assertThat(awaitEvent(updates, "MUSIC_QUEUE_UPDATED")).isNotNull();
    }

    @Test
    void aPreviewTellsWhatALinkIsWithoutAddingIt() {
        Guest host = guest("Host");
        String code = musicRoom(host);

        Map<String, Object> preview = post("/api/rooms/" + code + "/music/resolve", host.token(), Map.of("url", SPOTIFY));
        assertThat(preview).containsEntry("provider", "SPOTIFY").containsEntry("playable", true)
                .containsEntry("title", "Never Gonna Give You Up")
                .containsEntry("url", "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT")
                // Without a YouTube key the Spotify song is offered as it is, and YouTube is not asked
                .doesNotContainKey("youtubeMatches");
        assertThat(youTube.asked).isEmpty();

        Map<String, Object> jioSaavn = post("/api/rooms/" + code + "/music/resolve", host.token(),
                Map.of("url", "https://www.jiosaavn.com/song/tum-hi-ho/EToxUyFpcwQ"));
        assertThat(jioSaavn).containsEntry("provider", "JIOSAAVN").containsEntry("playable", false);
        assertThat((String) jioSaavn.get("reason")).contains("JioSaavn does not let other sites play its music");

        assertThat(queue(music(getRoom(host.token(), code)))).isEmpty();
    }

    @Test
    void songsThatCannotBePlayedAreRefusedWithTheReason() {
        Guest host = guest("Host");
        String code = musicRoom(host);

        assertRefused(host, code, "https://www.jiosaavn.com/song/tum-hi-ho/EToxUyFpcwQ", HttpStatus.BAD_REQUEST,
                "JioSaavn does not let other sites play its music");
        assertRefused(host, code, "https://music.apple.com/us/album/x/1559523357?i=1559523359",
                HttpStatus.BAD_REQUEST, "Apple Music songs can't be played here");
        assertRefused(host, code, "https://www.youtube.com/watch?v=NOTEXIST000", HttpStatus.BAD_REQUEST,
                "That song does not exist, or it is private.");
        assertRefused(host, code, "https://youtu.be/BLOCKED0000", HttpStatus.BAD_REQUEST,
                "The owner of that video does not allow it to be played on other sites.");
        assertRefused(host, code, "https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy", HttpStatus.BAD_REQUEST,
                "Paste the link of a single Spotify song");
        assertRefused(host, code, "https://www.example.com/page", HttpStatus.BAD_REQUEST,
                "That link is not a song this room can play");
        assertRefused(host, code, "http://cdn.example.com/song.mp3", HttpStatus.BAD_REQUEST, "https://");

        assertThat(queue(music(getRoom(host.token(), code)))).isEmpty();
    }

    @Test
    void aProviderThatCannotBeReachedDoesNotStopTheSong() {
        Guest host = guest("Host");
        String code = musicRoom(host);

        Map<String, Object> state = post("/api/rooms/" + code + "/music/queue", host.token(),
                Map.of("url", "https://www.youtube.com/watch?v=DOWN0000000"));

        assertThat(queue(state).get(0)).containsEntry("title", "YouTube video").doesNotContainKey("artworkUrl");
    }

    @Test
    void directAudioLinksAreNamedAfterTheirFile() {
        Guest host = guest("Host");
        String code = musicRoom(host);

        Map<String, Object> state = post("/api/rooms/" + code + "/music/queue", host.token(),
                Map.of("url", "https://cdn.example.com/music/Summer%20Breeze.flac"));

        Map<String, Object> track = queue(state).get(0);
        assertThat(track).containsEntry("title", "Summer Breeze");
        assertThat(source(track)).containsEntry("provider", "DIRECT_URL")
                .containsEntry("url", "https://cdn.example.com/music/Summer%20Breeze.flac");
        assertThat(oEmbed.asked).isEmpty(); // nothing to ask anyone about a file
    }

    @Test
    void aSongsDetailsAreAskedForOnce() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);

        post("/api/rooms/" + code + "/music/resolve", host.token(), Map.of("url", YOUTUBE_MUSIC));
        post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", YOUTUBE_MUSIC));
        // The same video as a plain YouTube link, by someone else
        post("/api/rooms/" + code + "/music/queue", member.token(),
                Map.of("url", "https://youtu.be/dQw4w9WgXcQ"));

        assertThat(oEmbed.asked).hasSize(1);
        assertThat(oEmbed.asked.get(0).toString())
                .startsWith("https://www.youtube.com/oembed?format=json&url=")
                .contains("dQw4w9WgXcQ");
    }

    @Test
    void aDoubleClickAddsTheSongOnceButSomeoneElseMayAddItToo() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);

        post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", SPOTIFY));
        assertRefused(host, code, SPOTIFY, HttpStatus.CONFLICT, "You just added that song");
        Map<String, Object> state = post("/api/rooms/" + code + "/music/queue", member.token(), Map.of("url", SPOTIFY));

        assertThat(queue(state)).hasSize(2);
    }

    @Test
    void theQueueHasALimit() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        for (int i = 0; i < 6; i++) {
            post("/api/rooms/" + code + "/music/queue", host.token(),
                    Map.of("url", "https://cdn.example.com/song-" + i + ".mp3"));
        }

        assertRefused(host, code, "https://cdn.example.com/one-more.mp3", HttpStatus.CONFLICT,
                "The queue is full: it holds 6 songs");
    }

    @Test
    void songsAddedAtTheSameMomentAreAllKept() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        int count = 5;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            List<Future<Map<String, Object>>> adds = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String url = "https://cdn.example.com/together-" + i + ".mp3";
                adds.add(pool.submit(() -> {
                    start.await();
                    return post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", url));
                }));
            }
            start.countDown();
            for (Future<Map<String, Object>> add : adds) {
                add.get();
            }
        } finally {
            pool.shutdownNow();
        }

        Map<String, Object> music = music(getRoom(host.token(), code));
        assertThat(queue(music)).hasSize(count);
        assertThat(number(music, "queueVersion")).isEqualTo(count);
    }

    @Test
    void onlyThoseAllowedMayAddAndOnlyToAMusicRoom() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        Guest outsider = guest("Outsider");
        String hostOnly = createRoom(host.token(), Map.of("name", "Mine", "type", "MUSIC", "playbackControl", "HOST_ONLY"));
        joinRoom(member.token(), hostOnly);
        String videoRoom = createRoom(host.token(), Map.of("name", "Films"));

        assertRefused(member, hostOnly, SPOTIFY, HttpStatus.FORBIDDEN, "Only the host can add songs in this room");
        assertRefused(outsider, hostOnly, SPOTIFY, HttpStatus.FORBIDDEN, "Join the room first");
        assertRefused(host, videoRoom, SPOTIFY, HttpStatus.CONFLICT, "This is a video room");
        assertThat(getRoom(host.token(), videoRoom)).doesNotContainKey("music");
    }

    @Test
    void theMusicGoesWithTheRoom() {
        Guest host = guest("Host");
        String code = musicRoom(host);
        post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", SPOTIFY));
        assertThat(redis.hasKey("room:{" + code + "}:music")).isTrue();

        leaveRoom(host.token(), code); // the host leaving closes the room

        assertThat(redis.hasKey("room:{" + code + "}:music")).isFalse();
    }

    // ---- helpers ------------------------------------------------------------------------------

    private String musicRoom(Guest host) {
        return createRoom(host.token(), Map.of("name", "Listening party", "type", "MUSIC"));
    }

    private void assertRefused(Guest who, String code, String url, HttpStatus status, String message) {
        ResponseEntity<Map<String, Object>> response = http.method(HttpMethod.POST)
                .uri("/api/rooms/" + code + "/music/queue")
                .header("Authorization", "Bearer " + who.token())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("url", url))
                .retrieve()
                .onStatus(s -> true, (request, reply) -> { })
                .toEntity(JSON);
        assertThat(response.getStatusCode()).as(url).isEqualTo(status);
        assertThat((String) response.getBody().get("detail")).as(url).contains(message);
    }

    private static String musicTopic(String code) {
        return "/topic/rooms/" + code + "/music";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> music(Map<String, Object> holder) {
        return (Map<String, Object>) holder.get("music");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> queue(Map<String, Object> music) {
        return (List<Map<String, Object>>) music.get("queue");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> source(Map<String, Object> track) {
        return (Map<String, Object>) track.get("source");
    }

    private static long number(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).longValue();
    }
}
