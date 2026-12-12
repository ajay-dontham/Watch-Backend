package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A music room's limits are checked when an upload starts, before a single byte of it is sent: the
 * room's uploaded songs together stay within their space, and a full queue takes no more. Uses
 * Redis database 1, with small limits.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=1",
        "app.music.max-room-bytes=1000000",
        "app.music.max-queue-size=1"
})
class MusicRoomLimitsIntegrationTest extends AbstractRoomIntegrationTest {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };

    private ResponseEntity<Map<String, Object>> startUpload(Guest who, String code, long size) {
        return http.method(HttpMethod.POST).uri("/api/rooms/" + code + "/music/upload/init")
                .header("Authorization", "Bearer " + who.token())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("filename", "song.mp3", "size", size))
                .retrieve()
                .onStatus(status -> true, (request, response) -> { })
                .toEntity(JSON);
    }

    @Test
    void aSongThatDoesNotFitTheRoomsSpaceIsRefusedBeforeItIsSent() {
        Guest host = guest("Host");
        String code = createRoom(host.token(), Map.of("name", "Big files", "type", "MUSIC"));

        ResponseEntity<Map<String, Object>> refused = startUpload(host, code, 1_500_000);

        assertThat(refused.getStatusCode().value()).isEqualTo(413);
        assertThat((String) refused.getBody().get("detail"))
                .startsWith("That song does not fit: the songs uploaded to a room can take up")
                .contains("Remove an uploaded song to make room.");
        assertThat(startUpload(host, code, 500_000).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void aFullQueueTakesNoUpload() {
        Guest host = guest("Host");
        String code = createRoom(host.token(), Map.of("name", "One song", "type", "MUSIC"));
        post("/api/rooms/" + code + "/music/queue", host.token(), Map.of("url", "https://cdn.example.com/one.mp3"));

        ResponseEntity<Map<String, Object>> refused = startUpload(host, code, 100_000);

        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).containsEntry("detail", "The queue is full: it holds 1 songs");
    }
}
