package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.messaging.simp.stomp.StompSession;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of chunked uploads: chunks sent as raw request bodies, in any order and more than
 * once; checks made before a chunk is read; what finishing, failing, cancelling and a closing room
 * do to the part file; and which stored videos are deleted when the room's video changes.
 * Needs the local PostgreSQL and Redis; uses Redis database 7 and its own upload folder. Chunks are
 * the smallest allowed (256 KB) and the size limit is 4 MB, so files stay small.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.data.redis.database=7",
        "app.rate-limit.enabled=false",
        "app.upload.dir=target/test-chunked-uploads",
        "app.upload.chunk-size=262144",
        "app.upload.max-file-bytes=4194304",
        "app.upload.max-concurrent-uploads=2"
})
class ChunkedUploadIntegrationTest extends AbstractRoomIntegrationTest {

    private static final int CHUNK = 262_144;
    private static final Path PARTS = Path.of("target", "test-chunked-uploads", "tmp");
    private static final byte[] MP4_HEADER = {0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient raw = HttpClient.newHttpClient();

    private record Answer(int status, Map<String, Object> body) {
    }

    @Test
    void aVideoArrivesInChunksInAnyOrderAndIsStreamedUnchanged() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        StompSession session = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> playback = subscribeJson(session, "/topic/rooms/" + code + "/playback");

        byte[] video = video(4 * CHUNK + 1000); // 5 chunks, the last one short
        Map<String, Object> init = start(host, code, "Holiday trip.mp4", video.length).body();
        String uploadId = (String) init.get("uploadId");
        assertThat(init).containsEntry("chunkSize", CHUNK).containsEntry("chunkCount", 5);

        // Backwards, and chunk 3 twice: it counts once
        for (int index : new int[] {4, 3, 3, 1}) {
            Answer answer = chunk(host, code, uploadId, index, slice(video, index));
            assertThat(answer.status()).isEqualTo(200);
            assertThat(answer.body().get("playback")).as("not complete yet").isNull();
        }
        Map<String, Object> status = status(host, code, uploadId).body();
        assertThat(status).containsEntry("receivedChunks", 3).containsEntry("complete", false);
        assertThat(status.get("receivedIndexes")).isEqualTo(List.of(1, 3, 4));

        chunk(host, code, uploadId, 0, slice(video, 0));
        Answer last = chunk(host, code, uploadId, 2, slice(video, 2));
        assertThat(last.status()).isEqualTo(200);
        Map<String, Object> source = source(last.body().get("playback"));
        assertThat(source).containsEntry("type", "UPLOAD").containsEntry("title", "Holiday trip");
        assertThat(source(await(playback))).isEqualTo(source);

        // Byte for byte what was sent
        HttpResponse<byte[]> download = raw.send(HttpRequest.newBuilder(uri((String) source.get("url"))).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(download.statusCode()).isEqualTo(200);
        assertThat(download.body()).isEqualTo(video);
        assertThat(partFiles()).doesNotContain(uploadId + ".part");
    }

    @Test
    void aFinishedUploadGivesTheSameAnswerAgainToAClientThatMissedIt() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        byte[] video = video(2 * CHUNK);
        String uploadId = (String) start(host, code, "clip.mp4", video.length).body().get("uploadId");
        chunk(host, code, uploadId, 0, slice(video, 0));
        Answer finished = chunk(host, code, uploadId, 1, slice(video, 1));

        // The answer to the last chunk was lost: sending it again, or asking, gives the same result
        Answer again = chunk(host, code, uploadId, 1, slice(video, 1));
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body().get("playback")).isEqualTo(finished.body().get("playback"));
        Map<String, Object> status = status(host, code, uploadId).body();
        assertThat(status).containsEntry("complete", true);
        assertThat(status.get("playback")).isEqualTo(finished.body().get("playback"));
    }

    @Test
    void chunksAreCheckedBeforeTheyAreRead() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        Guest stranger = guest("Stranger");
        String code = createRoom(host.token()); // everyone may control playback
        joinRoom(member.token(), code);
        byte[] video = video(2 * CHUNK);
        String uploadId = (String) start(host, code, "clip.mp4", video.length).body().get("uploadId");

        assertThat(chunk(host, code, uploadId, 0, new byte[1000]).status()).as("wrong length").isEqualTo(400);
        assertThat(chunk(host, code, uploadId, 2, new byte[CHUNK]).status()).as("no such chunk").isEqualTo(400);
        assertThat(chunk(host, code, "not-an-upload", 0, slice(video, 0)).status()).isEqualTo(404);
        // Only the person who started the upload can send to it or see it, even in their own room
        assertThat(chunk(member, code, uploadId, 0, slice(video, 0)).status()).isEqualTo(404);
        assertThat(status(member, code, uploadId).status()).isEqualTo(404);
        assertThat(chunk(stranger, code, uploadId, 0, slice(video, 0)).status()).isEqualTo(404);
        // Under another room's code it is not found either
        String otherRoom = createRoom(host.token());
        assertThat(chunk(host, otherRoom, uploadId, 0, slice(video, 0)).status()).isEqualTo(404);
        // A body without a length is refused before it is read
        HttpRequest unknownLength = HttpRequest.newBuilder(chunkUri(code, uploadId, 0))
                .header("Authorization", "Bearer " + host.token())
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(slice(video, 0))))
                .build();
        assertThat(raw.send(unknownLength, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(411);

        assertThat(status(host, code, uploadId).body()).containsEntry("receivedChunks", 0);
    }

    @Test
    void somethingThatIsNotAVideoIsRefusedAtItsFirstChunk() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        byte[] notAVideo = new byte[3 * CHUNK];
        new Random(1).nextBytes(notAVideo);
        String uploadId = (String) start(host, code, "renamed.mp4", notAVideo.length).body().get("uploadId");

        Answer first = chunk(host, code, uploadId, 0, slice(notAVideo, 0));
        assertThat(first.status()).isEqualTo(400);
        assertThat((String) first.body().get("detail")).startsWith("Unsupported file");
        // The rest is refused the same way, and the part file is gone
        assertThat(chunk(host, code, uploadId, 1, slice(notAVideo, 1)).status()).isEqualTo(400);
        assertThat(status(host, code, uploadId).status()).isEqualTo(400);
        assertThat(partFiles()).doesNotContain(uploadId + ".part");
    }

    @Test
    void cancellingFreesTheUploadsPlaceAndItsFile() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        byte[] video = video(2 * CHUNK);
        String first = (String) start(host, code, "a.mp4", video.length).body().get("uploadId");
        start(host, code, "b.mp4", video.length);
        chunk(host, code, first, 0, slice(video, 0));
        assertThat(partFiles()).contains(first + ".part");

        // Two in progress is this test's limit
        Answer third = start(host, code, "c.mp4", video.length);
        assertThat(third.status()).isEqualTo(429);
        assertThat((String) third.body().get("detail")).contains("2 uploads in progress");

        assertThat(cancel(host, code, first)).isEqualTo(204);
        assertThat(partFiles()).doesNotContain(first + ".part");
        assertThat(status(host, code, first).status()).isEqualTo(404);
        assertThat(start(host, code, "c.mp4", video.length).status()).isEqualTo(200);
    }

    @Test
    void closingTheRoomDiscardsItsUploads() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        byte[] video = video(2 * CHUNK);
        String uploadId = (String) start(host, code, "a.mp4", video.length).body().get("uploadId");
        chunk(host, code, uploadId, 0, slice(video, 0));

        leaveRoom(host.token(), code); // the host leaving closes the room

        assertThat(partFiles()).doesNotContain(uploadId + ".part");
        assertThat(status(host, code, uploadId).status()).isEqualTo(404);
    }

    @Test
    void filesOverTheLimitAreRefusedBeforeAnythingIsSent() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());

        Answer tooLarge = start(host, code, "big.mp4", 4L * 1024 * 1024 + 1);
        assertThat(tooLarge.status()).isEqualTo(413);
        assertThat((String) tooLarge.body().get("detail")).isEqualTo("That file is too large. The limit is 4 MB.");
        assertThat(start(host, code, "notes.txt", 1000).status()).isEqualTo(400);
    }

    @Test
    void changingTheVideoDeletesOnlyTheUploadItReplaces() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());

        String first = uploadWhole(host, code, "first.mp4", video(CHUNK + 10));
        String second = uploadWhole(host, code, "second.mp4", video(CHUNK + 20));
        assertThat(get(first)).as("replaced").isEqualTo(404);
        assertThat(get(second)).isEqualTo(200);

        put("/api/rooms/" + code + "/video", host.token(), Map.of("url", "https://example.com/film.mp4"));
        assertThat(get(second)).as("replaced by a link").isEqualTo(404);
    }

    @Test
    void twoUploadsFinishingAtOnceLeaveTheRoomOnAVideoThatExists() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 5; round++) {
                List<Callable<String>> uploads = new ArrayList<>();
                for (Guest who : List.of(host, member)) {
                    byte[] video = video(CHUNK + round + (who == host ? 1 : 2));
                    String uploadId = (String) start(who, code, "v.mp4", video.length).body().get("uploadId");
                    chunk(who, code, uploadId, 1, slice(video, 1));
                    uploads.add(() -> sourceUrl(chunk(who, code, uploadId, 0, slice(video, 0)).body().get("playback")));
                }
                List<Future<String>> done = pool.invokeAll(uploads);
                for (Future<String> each : done) {
                    each.get();
                }
                String current = (String) source(getRoom(host.token(), code).get("playback")).get("url");
                assertThat(get(current)).as("round " + round + ": the room's video exists").isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- helpers ------------------------------------------------------------------------

    private String uploadWhole(Guest who, String code, String filename, byte[] video) throws Exception {
        String uploadId = (String) start(who, code, filename, video.length).body().get("uploadId");
        int chunks = (video.length + CHUNK - 1) / CHUNK;
        Answer last = null;
        for (int index = 0; index < chunks; index++) {
            last = chunk(who, code, uploadId, index, slice(video, index));
        }
        return sourceUrl(last.body().get("playback"));
    }

    private Answer start(Guest who, String code, String filename, long size) throws Exception {
        String body = JSON.writeValueAsString(Map.of("filename", filename, "size", size));
        return send(HttpRequest.newBuilder(uri("/api/rooms/" + code + "/video/upload/init"))
                .header("Authorization", "Bearer " + who.token())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private Answer chunk(Guest who, String code, String uploadId, int index, byte[] bytes) throws Exception {
        return send(HttpRequest.newBuilder(chunkUri(code, uploadId, index))
                .header("Authorization", "Bearer " + who.token())
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)));
    }

    private Answer status(Guest who, String code, String uploadId) throws Exception {
        return send(HttpRequest.newBuilder(uri("/api/rooms/" + code + "/video/upload/" + uploadId))
                .header("Authorization", "Bearer " + who.token()).GET());
    }

    private int cancel(Guest who, String code, String uploadId) throws Exception {
        return send(HttpRequest.newBuilder(uri("/api/rooms/" + code + "/video/upload/" + uploadId))
                .header("Authorization", "Bearer " + who.token()).DELETE()).status();
    }

    private int get(String path) throws Exception {
        return raw.send(HttpRequest.newBuilder(uri(path)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @SuppressWarnings("unchecked")
    private Answer send(HttpRequest.Builder request) throws IOException, InterruptedException {
        HttpResponse<String> response = raw.send(request.build(), HttpResponse.BodyHandlers.ofString());
        Map<String, Object> body = response.body() == null || response.body().isBlank()
                ? Map.of()
                : JSON.readValue(response.body(), Map.class);
        return new Answer(response.statusCode(), body);
    }

    private URI chunkUri(String code, String uploadId, int index) {
        return uri("/api/rooms/" + code + "/video/upload/" + uploadId + "/chunks/" + index);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static byte[] slice(byte[] video, int index) {
        return Arrays.copyOfRange(video, index * CHUNK, Math.min(video.length, (index + 1) * CHUNK));
    }

    private static byte[] video(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        System.arraycopy(MP4_HEADER, 0, bytes, 0, MP4_HEADER.length);
        return bytes;
    }

    private static List<String> partFiles() throws IOException {
        if (!Files.isDirectory(PARTS)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(PARTS)) {
            return files.map(file -> file.getFileName().toString()).toList();
        }
    }

    private static String sourceUrl(Object playback) {
        return (String) source(playback).get("url");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> source(Object playback) {
        return (Map<String, Object>) ((Map<String, Object>) playback).get("source");
    }
}
