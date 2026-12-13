package com.watchparty.backend;

import com.watchparty.backend.service.OEmbedClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which room a code opens, asked before joining and without a token: what it shows, what it never gives
 * away, and how it is limited (small limits here, real Redis). YouTube's oEmbed is replaced by a stand-in,
 * so the tests never depend on the internet.
 * <p>
 * Uses Redis database 1, with MusicRoomLimitsIntegrationTest: all 16 are taken, and neither opens a
 * WebSocket (one context's background jobs would take another's connection records for stale ones).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.data.redis.database=1",
        "app.rate-limit.room-preview=5/1m",
        "app.rate-limit.unknown-room=3/1m"
})
class RoomPreviewIntegrationTest extends AbstractRoomIntegrationTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String SONG = "https://www.youtube.com/watch?v=dQw4w9WgXcQ";
    private static final String ARTWORK = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg";

    @TestConfiguration
    static class FakeProviders {
        /** YouTube's oEmbed, the same answer for every video. */
        @Bean
        @Primary
        OEmbedClient fakeOEmbed() {
            return endpoint -> Optional.of(new OEmbedClient.Answer(200, "Neon Tide", "Synthwave Kid - Topic", ARTWORK));
        }
    }

    /** What came back: the status, the headers, and the body as it was sent. */
    private record Answer(HttpStatusCode status, HttpHeaders headers, String body) {

        @SuppressWarnings("unchecked")
        Map<String, Object> json() {
            return JSON.readValue(body, Map.class);
        }

        String detail() {
            return (String) json().get("detail");
        }
    }

    @Autowired
    private StringRedisTemplate redis;

    // Counts are kept in Redis on purpose (they survive restarts); start each test from none
    @BeforeEach
    void forgetEarlierCounts() {
        Set<String> counters = redis.keys("ratelimit:*");
        if (counters != null && !counters.isEmpty()) {
            redis.delete(counters);
        }
    }

    @Test
    void aMusicRoomShowsItsNameHostListenersAndSong() {
        Guest host = guest("Asha");
        Guest member = guest("Ravi");
        String code = createRoom(host.token(), Map.of("name", "Sunday chill", "type", "MUSIC"));
        joinRoom(member.token(), code);
        assertThat(preview(code).json()).containsEntry("nowPlaying", null); // no song yet

        post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", SONG));
        Answer answer = preview(code);

        assertThat(answer.status()).isEqualTo(HttpStatus.OK);
        assertThat(answer.json()).containsOnlyKeys("code", "name", "type", "hostName", "participantCount",
                        "maxParticipants", "nowPlaying")
                .containsEntry("code", code)
                .containsEntry("name", "Sunday chill")
                .containsEntry("type", "MUSIC")
                .containsEntry("hostName", "Asha")
                .containsEntry("participantCount", 2)
                .containsEntry("maxParticipants", 4)
                .containsEntry("nowPlaying", Map.of("title", "Neon Tide", "artist", "Synthwave Kid",
                        "artworkUrl", ARTWORK, "provider", "YOUTUBE"));
        // Codes are not case-sensitive
        assertThat(preview(code.toLowerCase(Locale.ROOT)).json()).containsEntry("code", code);
    }

    @Test
    void aVideoRoomShowsTheTitleOfItsVideo() {
        Guest host = guest("Asha");
        String code = createRoom(host.token(), Map.of("name", "Friday movie night"));
        assertThat(preview(code).json()).containsEntry("type", "VIDEO").containsEntry("participantCount", 1)
                .containsEntry("nowPlaying", null); // no video yet

        put("/api/rooms/" + code + "/video", host.token(),
                Map.of("url", "https://www.youtube.com/watch?v=aqz-KE-bpKQ", "title", "Big Buck Bunny"));
        assertThat(preview(code).json()).containsEntry("nowPlaying", Map.of("title", "Big Buck Bunny"));

        // Chosen without a title: the file's name
        put("/api/rooms/" + code + "/video", host.token(), Map.of("url", "https://cdn.example.com/films/clip.mp4"));
        assertThat(preview(code).json()).containsEntry("nowPlaying", Map.of("title", "clip"));

        // A stream whose file name says nothing about it: nothing to show
        put("/api/rooms/" + code + "/video", host.token(), Map.of("url", "https://cdn.example.com/live/master.m3u8"));
        assertThat(preview(code).json()).containsEntry("nowPlaying", null);
    }

    @Test
    void nobodyButTheHostIsNamedAndNoIdTokenOrAddressIsGiven() {
        Guest host = guest("Hosting Asha");
        Guest ravi = guest("Secret Ravi");
        Guest mei = guest("Hidden Mei");
        String code = createRoom(host.token(), Map.of("name", "Sunday chill", "type", "MUSIC"));
        joinRoom(ravi.token(), code);
        joinRoom(mei.token(), code);
        // The song playing was added by someone else than the host
        post("/api/rooms/" + code + "/music/queue", ravi.token(), Map.of("url", SONG));

        Answer answer = preview(code);

        assertThat(answer.body()).contains("Hosting Asha")
                .doesNotContain("Secret Ravi", "Hidden Mei")
                .doesNotContain(host.id(), ravi.id(), mei.id())
                .doesNotContain(host.token(), ravi.token(), mei.token())
                // The song's address and id (its artwork, on YouTube's image host, is shown)
                .doesNotContain("youtube.com/watch", "\"dQw4w9WgXcQ\"");
        assertThat(answer.json()).containsEntry("participantCount", 3);
        @SuppressWarnings("unchecked")
        Map<String, Object> nowPlaying = (Map<String, Object>) answer.json().get("nowPlaying");
        assertThat(nowPlaying).containsOnlyKeys("title", "artist", "artworkUrl", "provider");
    }

    @Test
    void noTokenIsNeededButTheRoomsDetailsStillNeedOne() {
        Guest host = guest("Asha");
        String code = createRoom(host.token(), Map.of("name", "Sunday chill"));

        assertThat(preview(code).status()).isEqualTo(HttpStatus.OK);
        // A token that is no good does not matter either: none is needed
        assertThat(preview(code, "not-a-token").status()).isEqualTo(HttpStatus.OK);
        assertThat(exchange(HttpMethod.GET, "/api/rooms/" + code, null, null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void anUnknownOrClosedRoomIsNotFoundLikeWhenJoining() {
        Answer unknown = preview("QQQQQ2");
        assertThat(unknown.status()).isEqualTo(HttpStatus.NOT_FOUND);

        // The host left: the room closed for everyone
        Guest host = guest("Asha");
        String code = createRoom(host.token(), Map.of("name", "Short party"));
        assertThat(preview(code).status()).isEqualTo(HttpStatus.OK);
        leaveRoom(host.token(), code);
        Answer closed = preview(code);
        assertThat(closed.status()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<Map<String, Object>> join = http.post().uri("/api/rooms/QQQQQ3/join")
                .header("Authorization", "Bearer " + guestToken("Ravi"))
                .retrieve()
                .onStatus(status -> true, (request, response) -> { })
                .toEntity(new ParameterizedTypeReference<>() {
                });
        assertThat(join.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(unknown.detail()).isEqualTo(join.getBody().get("detail")).isEqualTo("Room not found");
        assertThat(closed.detail()).isEqualTo("Room not found");
    }

    @Test
    void aRoomWhoseHostIsGoneForGoodIsNotShown() {
        Guest host = guest("Asha");
        String code = createRoom(host.token(), Map.of("name", "Sunday chill"));
        // Its host has not connected yet: the room waits for them, and can be joined
        assertThat(preview(code).status()).isEqualTo(HttpStatus.OK);

        // Their time to come back is over: the room is closing (or closed by the time this asks)
        redis.opsForZSet().add("rooms:closing", code, System.currentTimeMillis() - 1_000);

        assertThat(preview(code).status()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aCodeThatCannotBeOneIsRefusedWithoutCountingAsARoomThatDoesNotExist() {
        for (String malformed : List.of("ABC", "ABCDEFG", "AB-CD1")) {
            Answer refused = preview(malformed);
            assertThat(refused.status()).as(malformed).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(refused.detail()).as(malformed).isEqualTo(
                    "That is not a room code: a room code has 6 letters and digits.");
        }
        // Nothing was looked up
        assertThat(redis.keys("ratelimit:unknown-room:*")).isEmpty();
    }

    @Test
    void previewsAreLimitedPerAddress() {
        Guest host = guest("Asha");
        String code = createRoom(host.token(), Map.of("name", "Busy room"));

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertThat(preview(code).status()).as("preview " + attempt).isEqualTo(HttpStatus.OK);
        }

        Answer refused = preview(code);
        assertThat(refused.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refused.detail()).startsWith("You are looking up rooms too quickly. Try again in ");
        assertThat(Long.parseLong(refused.headers().getFirst(HttpHeaders.RETRY_AFTER))).isBetween(1L, 60L);
        // Joining is not held back by it
        assertThat(joinRoom(guestToken("Ravi"), code)).containsEntry("code", code);
    }

    @Test
    void previewsOfCodesThatDoNotExistCountAgainstTheLimitOnTryingCodes() {
        Guest host = guest("Asha");
        String code = createRoom(host.token(), Map.of("name", "Sunday chill"));
        String member = guestToken("Ravi");

        for (String unknown : List.of("QQQQQ2", "QQQQQ3", "QQQQQ4")) {
            assertThat(preview(unknown).status()).as(unknown).isEqualTo(HttpStatus.NOT_FOUND);
        }

        // Every room lookup from this address is now refused, even of a room that exists: previews and joins
        Answer refused = preview(code);
        assertThat(refused.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refused.detail()).startsWith("Too many room codes that do not exist.");
        assertThat(exchange(HttpMethod.POST, "/api/rooms/" + code + "/join", member, null).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void joiningCodesThatDoNotExistCountsAgainstPreviewsToo() {
        Guest host = guest("Asha");
        String code = createRoom(host.token(), Map.of("name", "Sunday chill"));
        String prober = guestToken("Prober");

        for (String unknown : List.of("QQQQQ2", "QQQQQ3", "QQQQQ4")) {
            assertThat(exchange(HttpMethod.POST, "/api/rooms/" + unknown + "/join", prober, null).getStatusCode())
                    .as(unknown).isEqualTo(HttpStatus.NOT_FOUND);
        }

        assertThat(preview(code).status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    // ---- Helpers ----------------------------------------------------------------------------

    private Answer preview(String code) {
        return preview(code, null);
    }

    private Answer preview(String code, String token) {
        var request = http.get().uri("/api/rooms/" + code + "/preview");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        ResponseEntity<String> response = request.retrieve()
                .onStatus(status -> true, (req, res) -> { })
                .toEntity(String.class);
        return new Answer(response.getStatusCode(), response.getHeaders(), response.getBody());
    }
}
