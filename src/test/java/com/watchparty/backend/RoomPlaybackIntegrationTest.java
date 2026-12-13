package com.watchparty.backend;

import com.watchparty.backend.service.OEmbedClient;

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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.stomp.StompSession;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of synchronized playback, video sources, chat and clock sync, plus the CORS
 * rules a browser frontend depends on. Needs the local PostgreSQL and Redis; uses Redis database 14.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=14"
})
class RoomPlaybackIntegrationTest extends AbstractRoomIntegrationTest {

    private static final String VIDEO_URL = "https://cdn.example.com/movies/big-buck-bunny.mp4";
    private static final String BUNNY_ON_YOUTUBE = "Big Buck Bunny 60fps 4K - Official Blender Foundation Short Film";

    /** YouTube's oEmbed endpoint: a video's title, or no answer (unreachable, or too slow). */
    static class FakeOEmbed implements OEmbedClient {
        final List<URI> asked = new CopyOnWriteArrayList<>();

        @Override
        public Optional<Answer> fetch(URI endpoint) {
            asked.add(endpoint);
            if (endpoint.toString().contains("DOWN0000000")) {
                return Optional.empty();
            }
            return Optional.of(new Answer(200, BUNNY_ON_YOUTUBE, "Blender",
                    "https://i.ytimg.com/vi/aqz-KE-bpKQ/hqdefault.jpg"));
        }
    }

    @TestConfiguration
    static class FakeProvider {
        @Bean
        @Primary
        FakeOEmbed fakeOEmbed() {
            return new FakeOEmbed();
        }
    }

    @Autowired
    private FakeOEmbed oEmbed;

    @Autowired
    private StringRedisTemplate redis;

    @BeforeEach
    void forgetVideoTitles() {
        oEmbed.asked.clear();
        var keys = redis.keys("music:meta:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @Test
    void choosingAVideoAndPlaybackCommandsAreSynchronizedForEveryone() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);

        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> hostView = subscribeJson(hostSession, playbackTopic(code));
        BlockingQueue<Map<String, Object>> memberView = subscribeJson(memberSession, playbackTopic(code));

        // The host chooses a video: everyone gets it, paused at the start
        put("/api/rooms/" + code + "/video", host.token(), Map.of("url", VIDEO_URL, "title", "Big Buck Bunny"));
        for (BlockingQueue<Map<String, Object>> view : List.of(hostView, memberView)) {
            Map<String, Object> state = await(view);
            assertThat(source(state)).containsEntry("type", "DIRECT_URL").containsEntry("url", VIDEO_URL)
                    .containsEntry("title", "Big Buck Bunny");
            assertThat(state).containsEntry("playing", false);
            assertThat(number(state, "positionMs")).isZero();
            assertThat(number(state, "version")).isEqualTo(1);
        }

        // A member presses play at 0:12
        long before = System.currentTimeMillis();
        memberSession.send(playbackDestination(code), Map.of("playing", true, "positionMs", 12_000));
        for (BlockingQueue<Map<String, Object>> view : List.of(hostView, memberView)) {
            Map<String, Object> state = await(view);
            assertThat(state).containsEntry("playing", true).containsEntry("updatedBy", member.id());
            assertThat(number(state, "positionMs")).isEqualTo(12_000);
            assertThat(number(state, "version")).isEqualTo(2);
            assertThat(number(state, "updatedAt")).isBetween(before, System.currentTimeMillis());
            assertThat(number(state, "serverTime")).isGreaterThanOrEqualTo(number(state, "updatedAt"));
            assertThat(source(state)).containsEntry("url", VIDEO_URL); // every message is the complete state
        }

        // The host seeks to 1:30 at 1.5x speed
        hostSession.send(playbackDestination(code), Map.of("playing", true, "positionMs", 90_000, "playbackRate", 1.5));
        Map<String, Object> afterSeek = await(memberView);
        assertThat(afterSeek).containsEntry("playing", true).containsEntry("playbackRate", 1.5)
                .containsEntry("updatedBy", host.id());
        assertThat(number(afterSeek, "positionMs")).isEqualTo(90_000);
        assertThat(number(afterSeek, "version")).isEqualTo(3);

        // The host pauses; leaving the speed out keeps it
        hostSession.send(playbackDestination(code), Map.of("playing", false, "positionMs", 95_250));
        Map<String, Object> afterPause = await(memberView);
        assertThat(afterPause).containsEntry("playing", false).containsEntry("playbackRate", 1.5);
        assertThat(number(afterPause, "positionMs")).isEqualTo(95_250);
        assertThat(number(afterPause, "version")).isEqualTo(4);

        leaveRoom(host.token(), code);
    }

    @Test
    void someoneWhoJoinsLateStartsInSync() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        StompSession hostSession = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> hostView = subscribeJson(hostSession, playbackTopic(code));

        put("/api/rooms/" + code + "/video", host.token(), Map.of("url", VIDEO_URL));
        await(hostView);
        hostSession.send(playbackDestination(code), Map.of("playing", true, "positionMs", 30_000));
        await(hostView);

        // The join response already contains the current state...
        Guest late = guest("Late");
        Map<String, Object> playback = map(joinRoom(late.token(), code).get("playback"));
        assertThat(playback).containsEntry("playing", true);
        assertThat(number(playback, "positionMs")).isEqualTo(30_000);
        assertThat(number(playback, "version")).isEqualTo(2);
        assertThat(number(playback, "serverTime")).isGreaterThanOrEqualTo(number(playback, "updatedAt"));
        assertThat(source(playback)).containsEntry("url", VIDEO_URL);

        // ...and so does the snapshot a client gets when it (re)connects
        Map<String, Object> snapshot = await(subscribeJson(connect(late.token(), code), playbackDestination(code)));
        assertThat(snapshot).containsEntry("playing", true);
        assertThat(number(snapshot, "version")).isEqualTo(2);

        assertThat(getRoom(late.token(), code)).containsEntry("playbackControl", "EVERYONE");
        leaveRoom(host.token(), code);
    }

    @Test
    void roomWithoutAVideoHasAnEmptyStateAndRejectsPlaybackCommands() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        StompSession session = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> errors = subscribeJson(session, "/user/queue/errors");

        Map<String, Object> snapshot = await(subscribeJson(session, playbackDestination(code)));
        assertThat(snapshot).doesNotContainKey("source").containsEntry("playing", false);
        assertThat(number(snapshot, "version")).isZero();

        session.send(playbackDestination(code), Map.of("playing", true, "positionMs", 0));
        assertThat(await(errors)).containsEntry("message", "Choose a video first");

        // Malformed commands are rejected too
        session.send(playbackDestination(code), Map.of("playing", true, "positionMs", -5));
        assertThat((String) await(errors).get("message")).contains("positionMs");

        leaveRoom(host.token(), code);
    }

    @Test
    void aCommandMadeFromAnOlderStateIsRefusedOnlyWhenSomeoneElseChangedTheRoomSince() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);
        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> hostView = subscribeJson(hostSession, playbackTopic(code));
        BlockingQueue<Map<String, Object>> memberErrors = subscribeJson(memberSession, "/user/queue/errors");
        put("/api/rooms/" + code + "/video", host.token(), Map.of("url", VIDEO_URL));
        assertThat(number(await(hostView), "version")).isEqualTo(1);

        // Made from the state the room is at: applied and sent to everyone
        hostSession.send(playbackDestination(code), Map.of("playing", true, "positionMs", 1_000, "version", 1));
        Map<String, Object> playing = await(hostView);
        assertThat(playing).containsEntry("playing", true);
        assertThat(number(playing, "version")).isEqualTo(2);

        // Two quick commands from the same person, both made from version 2: both apply
        hostSession.send(playbackDestination(code), Map.of("playing", false, "positionMs", 2_000, "version", 2));
        hostSession.send(playbackDestination(code), Map.of("playing", false, "positionMs", 9_000, "version", 2));
        Map<String, Object> first = await(hostView);
        Map<String, Object> second = await(hostView);
        assertThat(List.of(number(first, "version"), number(second, "version"))).containsExactlyInAnyOrder(3L, 4L);
        assertThat(List.of(number(first, "positionMs"), number(second, "positionMs")))
                .containsExactlyInAnyOrder(2_000L, 9_000L);

        // The member acts on version 2, but the host changed the room since: refused, nothing changes
        memberSession.send(playbackDestination(code), Map.of("playing", true, "positionMs", 0, "version", 2));
        Map<String, Object> refusal = await(memberErrors);
        assertThat(refusal).containsEntry("message", "Someone else changed the playback at the same moment.")
                .containsEntry("destination", playbackDestination(code));
        assertNoMessage(hostView, Duration.ofMillis(500));

        // Made from the state the room is at now, it is applied
        memberSession.send(playbackDestination(code), Map.of("playing", true, "positionMs", 0, "version", 4));
        Map<String, Object> afterMember = await(hostView);
        assertThat(afterMember).containsEntry("playing", true).containsEntry("updatedBy", member.id());
        assertThat(number(afterMember, "version")).isEqualTo(5);

        leaveRoom(host.token(), code);
    }

    @Test
    void aStompFrameWithoutATokenIsRefusedLikeAConnectFrame() throws Exception {
        BlockingQueue<String> frames = new java.util.concurrent.LinkedBlockingQueue<>();
        var client = new org.springframework.web.socket.client.standard.StandardWebSocketClient();
        var socket = client.execute(new org.springframework.web.socket.handler.TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(org.springframework.web.socket.WebSocketSession session,
                                             org.springframework.web.socket.TextMessage message) {
                frames.add(message.getPayload());
            }
        }, "ws://localhost:" + port + "/ws").get(5, java.util.concurrent.TimeUnit.SECONDS);
        try {
            socket.sendMessage(new org.springframework.web.socket.TextMessage(
                    "STOMP\naccept-version:1.2\nhost:localhost\nheart-beat:0,0\n\n\u0000"));
            String answer = frames.poll(EVENT_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            assertThat(answer).as("the server's answer").isNotNull().startsWith("ERROR");
        } finally {
            if (socket.isOpen()) {
                socket.close();
            }
        }
    }

    @Test
    void hostOnlyRoomsLetOnlyTheHostControlPlayback() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token(), Map.of("name", "Movie night", "playbackControl", "HOST_ONLY"));
        joinRoom(member.token(), code);

        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> hostView = subscribeJson(hostSession, playbackTopic(code));
        BlockingQueue<Map<String, Object>> memberErrors = subscribeJson(memberSession, "/user/queue/errors");

        Map<String, String> video = Map.of("url", VIDEO_URL);
        assertThat(exchange(HttpMethod.PUT, "/api/rooms/" + code + "/video", member.token(), video).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        put("/api/rooms/" + code + "/video", host.token(), video);
        assertThat(number(await(hostView), "version")).isEqualTo(1);

        memberSession.send(playbackDestination(code), Map.of("playing", true, "positionMs", 5_000));
        assertThat((String) await(memberErrors).get("message")).contains("Only the host");
        assertNoMessage(hostView, Duration.ofMillis(500)); // nothing changed for anyone

        hostSession.send(playbackDestination(code), Map.of("playing", true, "positionMs", 5_000));
        assertThat(number(await(hostView), "version")).isEqualTo(2);

        assertThat(getRoom(member.token(), code)).containsEntry("playbackControl", "HOST_ONLY");
        leaveRoom(host.token(), code);
    }

    @Test
    void youTubeLinksAreRecognizedAndUnusableLinksRejected() {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        String videoPath = "/api/rooms/" + code + "/video";

        Map<String, Object> state = put(videoPath, host.token(), Map.of("url", "https://youtu.be/dQw4w9WgXcQ?t=42"));
        assertThat(source(state)).containsEntry("type", "YOUTUBE").containsEntry("videoId", "dQw4w9WgXcQ")
                .containsEntry("url", "https://www.youtube.com/watch?v=dQw4w9WgXcQ");

        for (String unusable : List.of("ftp://example.com/video.mp4", "javascript:alert(1)", "not a url",
                "https://www.youtube.com/feed/trending", "   ")) {
            assertThat(exchange(HttpMethod.PUT, videoPath, host.token(), Map.of("url", unusable)).getStatusCode())
                    .as(unusable).isEqualTo(HttpStatus.BAD_REQUEST);
        }

        Map<String, String> video = Map.of("url", VIDEO_URL);
        assertThat(exchange(HttpMethod.PUT, videoPath, guestToken("Outsider"), video).getStatusCode())
                .as("not a member").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange(HttpMethod.PUT, "/api/rooms/ZZZZZZ/video", host.token(), video).getStatusCode())
                .as("unknown room").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange(HttpMethod.PUT, videoPath, null, video).getStatusCode())
                .as("no token").isEqualTo(HttpStatus.UNAUTHORIZED);

        leaveRoom(host.token(), code);
    }

    @Test
    void aLinkChosenWithoutATitleGetsTheVideosOwn() {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        String videoPath = "/api/rooms/" + code + "/video";

        // A YouTube video: its title on YouTube, asked once and remembered
        assertThat(source(put(videoPath, host.token(), Map.of("url", "https://youtu.be/aqz-KE-bpKQ"))))
                .containsEntry("title", BUNNY_ON_YOUTUBE);
        put(videoPath, host.token(), Map.of("url", "https://www.youtube.com/watch?v=aqz-KE-bpKQ"));
        assertThat(oEmbed.asked).hasSize(1);
        assertThat(oEmbed.asked.get(0).toString()).startsWith("https://www.youtube.com/oembed?");

        // A title given is kept, and nobody is asked
        assertThat(source(put(videoPath, host.token(),
                Map.of("url", "https://youtu.be/dQw4w9WgXcQ", "title", "Our film"))))
                .containsEntry("title", "Our film");
        assertThat(oEmbed.asked).hasSize(1);

        // YouTube not answering: still named
        assertThat(source(put(videoPath, host.token(), Map.of("url", "https://youtu.be/DOWN0000000"))))
                .containsEntry("title", "YouTube video");

        // A file: its name
        assertThat(source(put(videoPath, host.token(),
                Map.of("url", "https://cdn.example.com/films/Holiday%20trip.mp4"))))
                .containsEntry("title", "Holiday trip");

        // A stream's playlist is named the same for every stream: no title
        assertThat(source(put(videoPath, host.token(),
                Map.of("url", "https://streams.example.com/live/master.m3u8"))))
                .doesNotContainKey("title");

        leaveRoom(host.token(), code);
    }

    @Test
    void chatMessagesAreBroadcastAndKeptForLateJoiners() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);

        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> hostChat = subscribeJson(hostSession, "/topic/rooms/" + code + "/chat");
        BlockingQueue<Map<String, Object>> memberErrors = subscribeJson(memberSession, "/user/queue/errors");

        memberSession.send(chatDestination(code), Map.of("text", "  hello everyone  "));
        Map<String, Object> message = await(hostChat);
        assertThat(message).containsEntry("text", "hello everyone").containsEntry("senderName", "Member")
                .containsEntry("senderId", member.id()).containsKeys("id", "sentAt");

        memberSession.send(chatDestination(code), Map.of("text", "   "));
        assertThat((String) await(memberErrors).get("message")).contains("empty");
        memberSession.send(chatDestination(code), Map.of("text", "x".repeat(501)));
        assertThat((String) await(memberErrors).get("message")).contains("500");
        assertNoMessage(hostChat, Duration.ofMillis(500));

        hostSession.send(chatDestination(code), Map.of("text", "welcome!"));
        await(hostChat);

        Guest late = guest("Late");
        joinRoom(late.token(), code);
        List<Map<String, Object>> history = await(subscribeJsonList(connect(late.token(), code), chatDestination(code)));
        assertThat(history).extracting(m -> m.get("text")).containsExactly("hello everyone", "welcome!");

        leaveRoom(host.token(), code);
    }

    @Test
    void clientsCanMeasureTheirClockOffset() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        StompSession session = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> replies = subscribeJson(session, "/user/queue/time");

        long clientTime = System.currentTimeMillis();
        session.send("/app/rooms/" + code + "/time", Map.of("clientTime", clientTime));

        Map<String, Object> reply = await(replies);
        assertThat(number(reply, "clientTime")).isEqualTo(clientTime);
        assertThat(number(reply, "serverTime")).isBetween(clientTime, System.currentTimeMillis());

        leaveRoom(host.token(), code);
    }

    @Test
    void clientsCannotPublishToTopicsOrMessageOtherRooms() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        String otherCode = createRoom(guestToken("Other host"));

        // Faking a playback state by sending straight to the topic gets the client disconnected
        StompSession forger = connect(host.token(), code);
        forger.send(playbackTopic(code), Map.of("playing", true, "positionMs", 0, "version", 999));
        awaitDisconnected(forger);

        StompSession intruder = connect(host.token(), code);
        intruder.send(chatDestination(otherCode), Map.of("text", "hi"));
        awaitDisconnected(intruder);

        leaveRoom(host.token(), code);
    }

    @Test
    void closingARoomRemovesItsPlaybackStateAndChat() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        StompSession session = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> chat = subscribeJson(session, "/topic/rooms/" + code + "/chat");

        put("/api/rooms/" + code + "/video", host.token(), Map.of("url", VIDEO_URL));
        session.send(chatDestination(code), Map.of("text", "bye"));
        await(chat);
        // room, participants, sessions, host-sessions, playback, chat
        assertThat(redis.keys("room:{" + code + "}*")).hasSize(6);

        leaveRoom(host.token(), code);

        assertThat(redis.keys("room:{" + code + "}*")).isEmpty();
    }

    @Test
    void browserFrontendsOnAllowedOriginsCanCallTheApi() {
        String frontend = "http://localhost:5173";

        ResponseEntity<Void> preflight = http.method(HttpMethod.OPTIONS).uri("/api/rooms")
                .header("Origin", frontend)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization,content-type")
                .retrieve().onStatus(status -> true, (request, response) -> { }).toBodilessEntity();
        assertThat(preflight.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(preflight.getHeaders().getAccessControlAllowOrigin()).isEqualTo(frontend);
        assertThat(preflight.getHeaders().getAccessControlAllowHeaders())
                .anyMatch(header -> header.equalsIgnoreCase("authorization"));

        ResponseEntity<Void> actual = http.post().uri("/api/auth/guest")
                .header("Origin", frontend)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("displayName", "Browser user"))
                .retrieve().toBodilessEntity();
        assertThat(actual.getHeaders().getAccessControlAllowOrigin()).isEqualTo(frontend);

        ResponseEntity<Void> foreign = http.method(HttpMethod.OPTIONS).uri("/api/rooms")
                .header("Origin", "https://evil.example")
                .header("Access-Control-Request-Method", "POST")
                .retrieve().onStatus(status -> true, (request, response) -> { }).toBodilessEntity();
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    private static String playbackTopic(String code) {
        return "/topic/rooms/" + code + "/playback";
    }

    private static String playbackDestination(String code) {
        return "/app/rooms/" + code + "/playback";
    }

    private static String chatDestination(String code) {
        return "/app/rooms/" + code + "/chat";
    }

    private static long number(Map<String, Object> json, String field) {
        return ((Number) json.get(field)).longValue();
    }

    private static Map<String, Object> source(Map<String, Object> playbackState) {
        return map(playbackState.get("source"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object json) {
        return (Map<String, Object>) json;
    }
}
