package com.watchparty.backend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.stomp.StompSession;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of the rate limits, with small limits so they are quick to reach.
 * Needs the local PostgreSQL and Redis; uses Redis database 9.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.sign-in=3/1m",
        "app.rate-limit.sign-up=2/1m",
        "app.rate-limit.guest=100/1m",
        "app.rate-limit.create-room=2/1m",
        "app.rate-limit.join-room=3/1m",
        "app.rate-limit.set-video=2/1m",
        "app.rate-limit.chat=3/2s",
        "app.rate-limit.playback=4/2s",
        "app.rate-limit.unknown-room=3/1m",
        "spring.data.redis.database=9"
})
class RateLimitIntegrationTest extends AbstractRoomIntegrationTest {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };

    /** What came back: the status, the headers, and the problem details if it was refused. */
    private record Answer(HttpStatusCode status, HttpHeaders headers, Map<String, Object> body) {

        String detail() {
            return body == null ? null : (String) body.get("detail");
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

    // ---- Signing in -------------------------------------------------------------------------

    @Test
    void signingInIsRefusedAfterTooManyAttempts() {
        Map<String, Object> wrong = Map.of(
                "email", "nobody-" + UUID.randomUUID() + "@example.com",
                "password", "not the right password");

        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(call("POST", "/api/auth/login", null, wrong).status())
                    .as("attempt " + attempt).isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        Answer refused = call("POST", "/api/auth/login", null, wrong);
        assertThat(refused.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refused.detail()).startsWith("Too many attempts. Try again in ");
        long retryAfter = Long.parseLong(refused.headers().getFirst(HttpHeaders.RETRY_AFTER));
        assertThat(retryAfter).isBetween(1L, 60L);
    }

    @Test
    void theRightPasswordIsRefusedTooOnceTheLimitIsReached() {
        String email = "limited-" + UUID.randomUUID() + "@example.com";
        String password = "correct horse battery";
        call("POST", "/api/auth/register", null, Map.of("displayName", "Asha", "email", email, "password", password));

        for (int attempt = 1; attempt <= 3; attempt++) {
            call("POST", "/api/auth/login", null, Map.of("email", email, "password", "a wrong guess"));
        }

        // Otherwise someone guessing passwords would learn when they got it right
        assertThat(call("POST", "/api/auth/login", null, Map.of("email", email, "password", password)).status())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void creatingAccountsIsLimited() {
        for (int account = 1; account <= 2; account++) {
            assertThat(register().status()).isEqualTo(HttpStatus.CREATED);
        }

        Answer refused = register();
        assertThat(refused.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refused.detail()).startsWith("Too many accounts were created from here. Try again in ");
    }

    // ---- Rooms ------------------------------------------------------------------------------

    @Test
    void creatingRoomsIsLimitedPerPerson() {
        String busy = guestToken("Busy");
        String other = guestToken("Other");
        Map<String, Object> room = Map.of("name", "Test room");

        assertThat(call("POST", "/api/rooms", busy, room).status()).isEqualTo(HttpStatus.CREATED);
        assertThat(call("POST", "/api/rooms", busy, room).status()).isEqualTo(HttpStatus.CREATED);

        Answer refused = call("POST", "/api/rooms", busy, room);
        assertThat(refused.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(refused.detail()).startsWith("You are creating rooms too quickly. Try again in ");

        // Someone else is not held back by it
        assertThat(call("POST", "/api/rooms", other, room).status()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void tryingRoomCodesIsLimited() {
        String guesser = guestToken("Guesser");

        for (String code : List.of("AAAAAA", "BBBBBB", "CCCCCC")) {
            assertThat(call("POST", "/api/rooms/" + code + "/join", guesser, null).status())
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }

        assertThat(call("POST", "/api/rooms/DDDDDD/join", guesser, null).status())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void changingTheVideoIsLimited() {
        String host = guestToken("Host");
        String code = createRoom(host);
        Map<String, Object> video = Map.of("url", "https://cdn.example.com/film.mp4");

        assertThat(call("PUT", "/api/rooms/" + code + "/video", host, video).status()).isEqualTo(HttpStatus.OK);
        assertThat(call("PUT", "/api/rooms/" + code + "/video", host, video).status()).isEqualTo(HttpStatus.OK);
        assertThat(call("PUT", "/api/rooms/" + code + "/video", host, video).status())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    // ---- Over the WebSocket -----------------------------------------------------------------

    @Test
    void chatMessagesSentTooQuicklyAreRefusedAndThenAllowedAgain() throws Exception {
        String host = guestToken("Host");
        String code = createRoom(host);
        StompSession session = connect(host, code);
        BlockingQueue<Map<String, Object>> chat = subscribeJson(session, "/topic/rooms/" + code + "/chat");
        BlockingQueue<Map<String, Object>> errors = subscribeJson(session, "/user/queue/errors");

        for (int message = 1; message <= 4; message++) {
            session.send("/app/rooms/" + code + "/chat", Map.of("text", "message " + message));
        }

        // Messages sent in the same instant are handled side by side: three of the four get
        // through, whichever they are
        Set<Object> delivered = new java.util.HashSet<>();
        for (int message = 1; message <= 3; message++) {
            delivered.add(await(chat).get("text"));
        }
        assertThat(delivered).hasSize(3).allMatch(text -> ((String) text).startsWith("message "));
        assertThat((String) await(errors).get("message"))
                .startsWith("You are sending messages too quickly. Try again in ");
        assertNoMessage(chat, java.time.Duration.ofMillis(500)); // the fourth was not delivered

        Thread.sleep(2_200); // the period is over
        session.send("/app/rooms/" + code + "/chat", Map.of("text", "after a pause"));
        assertThat(await(chat).get("text")).isEqualTo("after a pause");
        assertThat(session.isConnected()).as("being refused does not cost the connection").isTrue();
    }

    @Test
    void playbackCommandsSentTooQuicklyAreRefused() throws Exception {
        String host = guestToken("Host");
        String code = createRoom(host);
        put("/api/rooms/" + code + "/video", host, Map.of("url", "https://cdn.example.com/film.mp4"));
        StompSession session = connect(host, code);
        BlockingQueue<Map<String, Object>> playback = subscribeJson(session, "/topic/rooms/" + code + "/playback");
        BlockingQueue<Map<String, Object>> errors = subscribeJson(session, "/user/queue/errors");

        for (int command = 1; command <= 5; command++) {
            session.send("/app/rooms/" + code + "/playback", Map.of("playing", false, "positionMs", command * 1000));
        }

        // Four of the five get through, whichever they are
        Set<Object> applied = new java.util.HashSet<>();
        for (int command = 1; command <= 4; command++) {
            applied.add(await(playback).get("positionMs"));
        }
        assertThat(applied).hasSize(4);
        assertThat((String) await(errors).get("message"))
                .startsWith("You are controlling the video too quickly. Try again in ");
        assertNoMessage(playback, java.time.Duration.ofMillis(500));
    }

    @Test
    void oneChattyPersonDoesNotSilenceAnother() throws Exception {
        String host = guestToken("Host");
        String member = guestToken("Member");
        String code = createRoom(host);
        joinRoom(member, code);
        StompSession hostSession = connect(host, code);
        StompSession memberSession = connect(member, code);
        BlockingQueue<Map<String, Object>> chat = subscribeJson(hostSession, "/topic/rooms/" + code + "/chat");

        for (int message = 1; message <= 5; message++) {
            hostSession.send("/app/rooms/" + code + "/chat", Map.of("text", "host " + message));
        }
        memberSession.send("/app/rooms/" + code + "/chat", Map.of("text", "from the member"));

        boolean memberWasHeard = false;
        for (int received = 0; received < 4; received++) { // three from the host, one from the member
            memberWasHeard |= "from the member".equals(await(chat).get("text"));
        }
        assertThat(memberWasHeard).isTrue();
    }

    // ---- Helpers ----------------------------------------------------------------------------

    private Answer register() {
        return call("POST", "/api/auth/register", null, Map.of(
                "displayName", "Asha",
                "email", "asha-" + UUID.randomUUID() + "@example.com",
                "password", "correct horse battery"));
    }

    /** A request whose answer is returned whatever its status. */
    private Answer call(String method, String path, String token, Object body) {
        var request = http.method(org.springframework.http.HttpMethod.valueOf(method)).uri(path);
        if (token != null) {
            request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return request.exchange((sent, response) -> {
            boolean hasJson = response.getHeaders().getContentType() != null
                    && response.getHeaders().getContentType().getSubtype().contains("json");
            return new Answer(response.getStatusCode(), response.getHeaders(), hasJson ? response.bodyTo(JSON) : null);
        });
    }

    @Test
    void tryingRoomCodesThatDoNotExistIsLimitedAndThenEveryLookupIsRefused() {
        String hostToken = guestToken("Host");
        String realCode = createRoom(hostToken);
        String prober = guestToken("Prober");

        for (String unknown : List.of("AAAAA2", "AAAAA3", "AAAAA4")) {
            assertThat(roomStatus(prober, unknown)).isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThat(roomStatus(prober, "AAAAA5")).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        // Now even a room that exists gives nothing away, whichever way it is asked about
        assertThat(roomStatus(prober, realCode)).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(exchange(HttpMethod.POST, "/api/rooms/" + realCode + "/join", prober, null).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

}
