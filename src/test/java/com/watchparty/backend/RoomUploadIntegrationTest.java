package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.BlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of uploaded videos: upload, original-quality streaming with seeking, validation,
 * and deletion. Needs the local PostgreSQL and Redis; uses Redis database 13 and its own upload folder.
 * The upload limit is lowered to 1 MB here so the "too large" case stays fast.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.data.redis.database=13",
        "app.rate-limit.enabled=false",
        "app.upload.dir=target/test-uploads",
        "spring.servlet.multipart.max-file-size=1MB",
        "spring.servlet.multipart.max-request-size=3MB"
})
class RoomUploadIntegrationTest extends AbstractRoomIntegrationTest {

    private static final Path UPLOAD_DIR = Path.of("target", "test-uploads");
    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };
    private static final byte[] MP4_HEADER = {0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
    private static final byte[] WEBM_HEADER = {0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 1, 0, 0, 0, 0, 0, 0, 0x1F};

    @Test
    void uploadedVideoIsSharedWithTheRoomAndStreamedUnchanged() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);
        StompSession hostSession = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> hostView = subscribeJson(hostSession, "/topic/rooms/" + code + "/playback");

        // A member uploads; the whole room is switched to that video, paused at the start
        byte[] video = video(MP4_HEADER, 300_000);
        ResponseEntity<Map<String, Object>> response = upload(member.token(), code, "Holiday trip.mp4", video, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        Map<String, Object> source = source(await(hostView));
        assertThat(source).containsEntry("type", "UPLOAD").containsEntry("title", "Holiday trip");
        String url = (String) source.get("url");
        assertThat(url).startsWith("/api/rooms/" + code + "/video/file/");
        assertThat(source(response.getBody())).containsEntry("url", url);

        // A <video> element fetches it without an Authorization header and gets the exact bytes back
        ResponseEntity<byte[]> whole = download(url, null);
        assertThat(whole.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(whole.getHeaders().getContentType()).isEqualTo(MediaType.parseMediaType("video/mp4"));
        assertThat(whole.getHeaders().getFirst("Accept-Ranges")).isEqualTo("bytes");
        assertThat(whole.getBody()).isEqualTo(video);

        // Seeking: the browser asks for a byte range
        ResponseEntity<byte[]> part = download(url, "bytes=100000-100999");
        assertThat(part.getStatusCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT);
        assertThat(part.getHeaders().getFirst("Content-Range")).isEqualTo("bytes 100000-100999/" + video.length);
        assertThat(part.getBody()).isEqualTo(Arrays.copyOfRange(video, 100_000, 101_000));

        leaveRoom(host.token(), code);
    }

    @Test
    void anExplicitTitleIsKeptAndOtherContainersAreServedWithTheirType() {
        Guest host = guest("Host");
        String code = createRoom(host.token());

        ResponseEntity<Map<String, Object>> response =
                upload(host.token(), code, "clip.webm", video(WEBM_HEADER, 50_000), "  Our clip  ");

        Map<String, Object> source = source(response.getBody());
        assertThat(source).containsEntry("title", "Our clip");
        assertThat(download((String) source.get("url"), null).getHeaders().getContentType())
                .isEqualTo(MediaType.parseMediaType("video/webm"));

        leaveRoom(host.token(), code);
    }

    @Test
    void filesThatAreNotVideosAreRejected() {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        byte[] html = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);

        assertThat(upload(host.token(), code, "notes.txt", video(MP4_HEADER, 1_000), null).getStatusCode())
                .as("unsupported extension").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(upload(host.token(), code, "page.mp4", html, null).getStatusCode())
                .as("not really an mp4").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(upload(host.token(), code, "mismatch.webm", video(MP4_HEADER, 1_000), null).getStatusCode())
                .as("content does not match the extension").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(upload(host.token(), code, "empty.mp4", new byte[0], null).getStatusCode())
                .as("empty file").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(upload(host.token(), code, "clip.mp4", video(MP4_HEADER, 1_000), "t".repeat(201)).getStatusCode())
                .as("title too long").isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(Files.exists(UPLOAD_DIR.resolve(code))).as("nothing was stored").isFalse();
        leaveRoom(host.token(), code);
    }

    @Test
    void filesOverTheSizeLimitAreRejected() {
        Guest host = guest("Host");
        String code = createRoom(host.token());

        ResponseEntity<Map<String, Object>> response =
                upload(host.token(), code, "huge.mp4", video(MP4_HEADER, 1_500_000), null);

        assertThat(response.getStatusCode().value()).isEqualTo(413);
        leaveRoom(host.token(), code);
    }

    @Test
    void onlyPeopleWhoMayControlPlaybackCanUpload() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token(), Map.of("name", "Movie night", "playbackControl", "HOST_ONLY"));
        joinRoom(member.token(), code);
        byte[] video = video(MP4_HEADER, 1_000);

        assertThat(upload(member.token(), code, "a.mp4", video, null).getStatusCode())
                .as("member of a host-only room").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(upload(guestToken("Outsider"), code, "a.mp4", video, null).getStatusCode())
                .as("not in the room").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(upload(null, code, "a.mp4", video, null).getStatusCode())
                .as("no token").isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(upload(host.token(), "ZZZZZZ", "a.mp4", video, null).getStatusCode())
                .as("unknown room").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(upload(host.token(), code, "a.mp4", video, null).getStatusCode())
                .as("the host").isEqualTo(HttpStatus.OK);

        leaveRoom(host.token(), code);
    }

    @Test
    void choosingAnotherVideoDeletesThePreviousUpload() {
        Guest host = guest("Host");
        String code = createRoom(host.token());

        String first = url(upload(host.token(), code, "first.mp4", video(MP4_HEADER, 10_000), null));
        String second = url(upload(host.token(), code, "second.mp4", video(MP4_HEADER, 20_000), null));
        assertThat(download(first, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(download(second, null).getStatusCode()).isEqualTo(HttpStatus.OK);

        // (Titled, so the server has no reason to ask YouTube for one)
        put("/api/rooms/" + code + "/video", host.token(),
                Map.of("url", "https://youtu.be/dQw4w9WgXcQ", "title", "A YouTube video"));
        assertThat(download(second, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        leaveRoom(host.token(), code);
    }

    @Test
    void closingTheRoomDeletesItsUploadedVideo() {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        String url = url(upload(host.token(), code, "movie.mp4", video(MP4_HEADER, 10_000), null));
        assertThat(download(url, null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(Files.isDirectory(UPLOAD_DIR.resolve(code))).isTrue();

        leaveRoom(host.token(), code);

        assertThat(download(url, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(Files.exists(UPLOAD_DIR.resolve(code))).isFalse();
    }

    @Test
    void unknownVideosAreNotFound() {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        String base = "/api/rooms/" + code + "/video/file/";

        assertThat(download(base + "6f1c1f0e-2f0b-4d0a-9a43-0d6d5a1f7c11", null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(download(base + "not-an-id", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(download(base + "..%2F..%2Fpom.xml", null).getStatusCode().is4xxClientError()).isTrue();

        leaveRoom(host.token(), code);
    }

    // ---- helpers ------------------------------------------------------------------------

    /** Pseudo-random bytes that start like a real video container. */
    @Test
    void aRangePastTheEndIsRefusedWithoutSendingTheFile() {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        byte[] video = video(MP4_HEADER, 300_000);
        String url = url(upload(host.token(), code, "clip.mp4", video, null));

        ResponseEntity<byte[]> pastTheEnd = download(url, "bytes=300000-");
        assertThat(pastTheEnd.getStatusCode()).isEqualTo(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
        assertThat(pastTheEnd.getHeaders().getFirst("Content-Range")).isEqualTo("bytes */300000");
        assertThat(pastTheEnd.getBody()).as("no body").isNullOrEmpty();

        // The last byte is still served
        ResponseEntity<byte[]> lastByte = download(url, "bytes=299999-");
        assertThat(lastByte.getStatusCode()).isEqualTo(HttpStatus.PARTIAL_CONTENT);
        assertThat(lastByte.getBody()).containsExactly(video[299_999]);
    }

    @Test
    void headRequestsGetTheHeadersOfTheVideoWithoutItsBytes() {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        String url = url(upload(host.token(), code, "clip.mp4", video(MP4_HEADER, 300_000), null));

        ResponseEntity<Void> head = http.head().uri(url).retrieve().toBodilessEntity();

        assertThat(head.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(head.getHeaders().getContentLength()).isEqualTo(300_000);
        assertThat(head.getHeaders().getFirst("Accept-Ranges")).isEqualTo("bytes");
    }

    private static byte[] video(byte[] header, int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        System.arraycopy(header, 0, bytes, 0, Math.min(header.length, size));
        return bytes;
    }

    private ResponseEntity<Map<String, Object>> upload(String token, String code, String filename, byte[] content,
                                                       String title) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return filename;
            }
        });
        if (title != null) {
            form.add("title", title);
        }

        RestClient.RequestBodySpec request = http.post().uri("/api/rooms/" + code + "/video/upload");
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return request.contentType(MediaType.MULTIPART_FORM_DATA).body(form).retrieve()
                .onStatus(status -> true, (req, res) -> { })
                .toEntity(JSON);
    }

    private ResponseEntity<byte[]> download(String url, String range) {
        RestClient.RequestHeadersSpec<?> request = http.get().uri(url);
        if (range != null) {
            request.header("Range", range);
        }
        return request.retrieve().onStatus(status -> true, (req, res) -> { }).toEntity(byte[].class);
    }

    private static String url(ResponseEntity<Map<String, Object>> uploadResponse) {
        assertThat(uploadResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        return (String) source(uploadResponse.getBody()).get("url");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> source(Map<String, Object> playbackState) {
        return (Map<String, Object>) playbackState.get("source");
    }
}
