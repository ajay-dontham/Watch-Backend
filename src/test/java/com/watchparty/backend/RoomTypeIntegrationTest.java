package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.stomp.StompSession;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Video rooms and music rooms: the type is chosen at creation, reported with the room, checked when
 * someone joins, and video playback is refused in music rooms. Needs the local PostgreSQL and Redis;
 * uses Redis database 12.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=12"
})
class RoomTypeIntegrationTest extends AbstractRoomIntegrationTest {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void aRoomIsAVideoRoomUnlessCreatedAsAMusicRoom() {
        String host = guestToken("Host");
        long before = System.currentTimeMillis();

        Map<String, Object> video = post("/api/rooms", host, Map.of("name", "Movie night"));
        assertThat(video).containsEntry("type", "VIDEO").containsKey("playback");

        Map<String, Object> music = post("/api/rooms", host, Map.of("name", "Listening party", "type", "MUSIC"));
        assertThat(music).containsEntry("type", "MUSIC")
                // A music room has no video playback state...
                .doesNotContainKey("playback");
        // ...but still says what time it is on the server, for the host's grace deadline
        assertThat(((Number) music.get("serverTime")).longValue()).isGreaterThanOrEqualTo(before);

        Map<String, Object> details = getRoom(host, (String) music.get("code"));
        assertThat(details).containsEntry("type", "MUSIC").doesNotContainKey("playback").containsKey("serverTime");
        assertThat(getRoom(host, (String) video.get("code"))).containsEntry("type", "VIDEO").containsKey("playback");
    }

    @Test
    void joiningAsTheWrongTypeIsRefusedWithoutTakingAPlace() {
        String host = guestToken("Host");
        String member = guestToken("Member");
        String musicRoom = createRoom(host, Map.of("name", "Listening party", "type", "MUSIC"));
        String videoRoom = createRoom(host, Map.of("name", "Movie night", "type", "VIDEO"));

        // Opened as a video room: refused, and the answer names the real type
        ResponseEntity<Map<String, Object>> refused = join(member, musicRoom, "VIDEO");
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refused.getBody()).containsEntry("code", "ROOM_TYPE_MISMATCH").containsEntry("roomType", "MUSIC");
        assertThat(participantCount(host, musicRoom)).isEqualTo(1);

        // The reverse, too
        ResponseEntity<Map<String, Object>> reverse = join(member, videoRoom, "MUSIC");
        assertThat(reverse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(reverse.getBody()).containsEntry("roomType", "VIDEO");
        assertThat(participantCount(host, videoRoom)).isEqualTo(1);

        // The right type joins
        ResponseEntity<Map<String, Object>> joined = join(member, musicRoom, "MUSIC");
        assertThat(joined.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(joined.getBody()).containsEntry("type", "MUSIC");
        assertThat(participantCount(host, musicRoom)).isEqualTo(2);

        // Without a type, any room can be joined (older clients do this)
        assertThat(join(member, videoRoom, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(participantCount(host, videoRoom)).isEqualTo(2);
    }

    @Test
    void anUnknownTypeIsABadRequestAndAnUnknownRoomStaysNotFound() {
        String host = guestToken("Host");
        String code = createRoom(host, Map.of("name", "Listening party", "type", "MUSIC"));

        assertThat(join(guestToken("Member"), code, "PODCAST").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(join(guestToken("Member"), "ZZZZZZ", "MUSIC").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(request("POST", "/api/rooms", host, Map.of("name", "x", "type", "PODCAST")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void aMusicRoomRefusesVideosOverRestAndWebSocket() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token(), Map.of("name", "Listening party", "type", "MUSIC"));

        ResponseEntity<Map<String, Object>> setVideo = request("PUT", "/api/rooms/" + code + "/video", host.token(),
                Map.of("url", "https://cdn.example.com/movie.mp4"));
        assertThat(setVideo.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(setVideo.getBody()).containsEntry("detail", "This is a music room: it plays songs, not videos");

        ResponseEntity<Map<String, Object>> upload = request("POST", "/api/rooms/" + code + "/video/upload/init",
                host.token(), Map.of("filename", "movie.mp4", "size", 1000));
        assertThat(upload.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        StompSession session = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> errors = subscribeJson(session, "/user/queue/errors");
        BlockingQueue<Map<String, Object>> playback = subscribeJson(session, "/topic/rooms/" + code + "/playback");
        session.send("/app/rooms/" + code + "/playback", Map.of("playing", true, "positionMs", 0));

        Map<String, Object> error = await(errors);
        assertThat(error).containsEntry("message", "This is a music room: it plays songs, not videos")
                .containsEntry("destination", "/app/rooms/" + code + "/playback");
        assertNoMessage(playback, Duration.ofMillis(500));
    }

    @Test
    void aVideoRoomKeepsWorkingAsBefore() {
        String host = guestToken("Host");
        String code = createRoom(host); // no type, like the frontend before music rooms existed

        Map<String, Object> state = put("/api/rooms/" + code + "/video", host,
                Map.of("url", "https://cdn.example.com/movie.mp4"));
        assertThat(state).containsEntry("playing", false);
        assertThat(getRoom(host, code)).containsEntry("type", "VIDEO");
    }

    @Test
    void roomsStoredBeforeRoomTypesExistedAreVideoRooms() {
        String host = guestToken("Host");
        String code = createRoom(host);

        // What a room looked like in Redis before this version: no "type"
        String key = "room:{" + code + "}";
        ObjectNode stored = (ObjectNode) jsonMapper.readTree(redis.opsForValue().get(key));
        stored.remove("type");
        redis.opsForValue().set(key, jsonMapper.writeValueAsString(stored), Duration.ofHours(1));

        assertThat(getRoom(host, code)).containsEntry("type", "VIDEO");
        assertThat(join(guestToken("Member"), code, "VIDEO").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map<String, Object>> join(String token, String code, String type) {
        String path = "/api/rooms/" + code + "/join" + (type == null ? "" : "?type=" + type);
        return request("POST", path, token, null);
    }

    private int participantCount(String token, String code) {
        return ((List<?>) getRoom(token, code).get("participants")).size();
    }

    /** Any request, answered whatever its status, with the JSON body (problem details on errors). */
    private ResponseEntity<Map<String, Object>> request(String method, String path, String token, Object body) {
        var spec = http.method(org.springframework.http.HttpMethod.valueOf(method)).uri(path)
                .header("Authorization", "Bearer " + token);
        if (body != null) {
            spec.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return spec.retrieve().onStatus(status -> true, (req, res) -> { }).toEntity(JSON);
    }
}
