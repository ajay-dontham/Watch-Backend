package com.watchparty.backend;

import com.watchparty.backend.entity.AudioFile;
import com.watchparty.backend.repository.AudioFileRepository;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.messaging.simp.stomp.StompSession;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Songs uploaded to a music room: sent in chunks (each checked against its SHA-256), stored byte for
 * byte, described in PostgreSQL, added to the queue, served back unchanged with ranges, and deleted
 * with the room. Uses Redis database 5 and its own upload folder.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.data.redis.database=5",
        "app.rate-limit.enabled=false",
        "app.upload.dir=target/test-music-uploads",
        "app.upload.chunk-size=262144",
        "app.music.max-upload-bytes=3145728"
})
class MusicUploadIntegrationTest extends AbstractRoomIntegrationTest {

    private static final int CHUNK = 262_144;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record Answer(int status, Map<String, Object> body) {
    }

    private final HttpClient raw = HttpClient.newHttpClient();

    @Autowired
    private AudioFileRepository audioFiles;

    @Test
    void aSongIsStoredExactlyAsUploadedDescribedAndQueuedForEveryone() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(memberSession, "/topic/rooms/" + code + "/music");
        byte[] song = audio("mp3", 700_000); // three chunks

        Answer started = start(host, code, Map.of("filename", "C:\\Music\\Midnight City.mp3", "size", song.length,
                "title", "Midnight City", "artist", "M83", "album", "Hurry Up, We're Dreaming", "durationMs", 243_000));
        assertThat(started.status()).isEqualTo(200);
        String uploadId = (String) started.body().get("uploadId");
        assertThat(started.body()).containsEntry("chunkCount", 3);

        Answer last = null;
        for (int index = 0; index < 3; index++) {
            last = chunk(host, code, uploadId, index, slice(song, index), true);
            assertThat(last.status()).as("chunk " + index).isEqualTo(200);
        }

        Map<String, Object> music = map(last.body().get("music"));
        assertThat(last.body().get("playback")).isNull();
        Map<String, Object> track = queue(music).get(0);
        assertThat(track)
                .containsEntry("title", "Midnight City")
                .containsEntry("artist", "M83")
                .containsEntry("album", "Hurry Up, We're Dreaming")
                .containsEntry("durationMs", 243_000)
                .containsEntry("addedByName", "Host");
        Map<String, Object> source = map(track.get("source"));
        assertThat(source).containsEntry("provider", "UPLOAD");
        String fileUrl = (String) source.get("url");
        assertThat(fileUrl).startsWith("/api/rooms/" + code + "/music/file/");
        assertThat(music).containsEntry("currentTrackId", track.get("id"));
        assertThat(awaitEvent(updates, "MUSIC_TRACK_CHANGED")).isNotNull();

        // Served back byte for byte, without a token, as the original kind of file
        HttpResponse<byte[]> download = raw.send(HttpRequest.newBuilder(uri(fileUrl)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(download.statusCode()).isEqualTo(200);
        assertThat(download.headers().firstValue("Content-Type")).hasValue("audio/mpeg");
        assertThat(download.body()).isEqualTo(song);

        // ...and in ranges, for seeking
        HttpResponse<byte[]> part = raw.send(HttpRequest.newBuilder(uri(fileUrl)).header("Range", "bytes=1000-1999").build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(part.statusCode()).isEqualTo(206);
        assertThat(part.body()).isEqualTo(Arrays.copyOfRange(song, 1000, 2000));

        // Described in PostgreSQL; the file itself is not there
        AudioFile record = audioFiles.findById(UUID.fromString((String) track.get("id"))).orElseThrow();
        assertThat(record.getRoomCode()).isEqualTo(code);
        assertThat(record.getOriginalFilename()).isEqualTo("Midnight City.mp3"); // a name, never a path
        assertThat(record.getObjectKey()).isEqualTo(code + "/" + track.get("id") + ".mp3");
        assertThat(record.getSizeBytes()).isEqualTo(song.length);
        assertThat(record.getMimeType()).isEqualTo("audio/mpeg");
        assertThat(record.getSha256()).isEqualTo(sha256Hex(song));
        assertThat(record.getDurationMs()).isEqualTo(243_000L);
        assertThat(record.getUploadedBy()).isEqualTo(UUID.fromString(host.id()));
        assertThat(record.getUploadedAt()).isNotNull();
        assertThat(record.getDeletedAt()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"wav, audio/wav", "flac, audio/flac", "m4a, audio/mp4", "ogg, audio/ogg", "opus, audio/ogg", "aac, audio/aac"})
    void everySupportedFormatIsKeptAsItIs(String extension, String contentType) throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        byte[] song = audio(extension, 300_000);

        Map<String, Object> music = upload(host, code, "song." + extension, song);

        String fileUrl = (String) map(queue(music).get(0).get("source")).get("url");
        HttpResponse<byte[]> download = raw.send(HttpRequest.newBuilder(uri(fileUrl)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(download.headers().firstValue("Content-Type")).hasValue(contentType);
        assertThat(sha256Hex(download.body())).isEqualTo(sha256Hex(song));
        // Without a title from the browser, the file's name
        assertThat(queue(music).get(0)).containsEntry("title", "song");
    }

    @Test
    void aChunkDamagedOnTheWayIsRefusedAndAcceptedWhenSentAgain() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        byte[] song = audio("flac", 400_000);
        String uploadId = (String) start(host, code, Map.of("filename", "a.flac", "size", song.length)).body().get("uploadId");

        byte[] damaged = slice(song, 0).clone();
        damaged[5000] ^= 0x01; // one bit flipped
        Answer refused = send(HttpRequest.newBuilder(chunkUri(code, uploadId, 0))
                .header("Authorization", "Bearer " + host.token())
                .header("Content-Type", "application/octet-stream")
                .header("Content-Digest", digestOf(slice(song, 0))) // the digest of what was meant
                .PUT(HttpRequest.BodyPublishers.ofByteArray(damaged)));

        assertThat(refused.status()).isEqualTo(400);
        assertThat(refused.body()).containsEntry("code", "CHUNK_DIGEST_MISMATCH");
        assertThat((List<?>) status(host, code, uploadId).body().get("receivedIndexes")).isEmpty();

        assertThat(chunk(host, code, uploadId, 0, slice(song, 0), true).status()).isEqualTo(200);
        Answer last = chunk(host, code, uploadId, 1, slice(song, 1), true);
        String fileUrl = (String) map(queue(map(last.body().get("music"))).get(0).get("source")).get("url");
        byte[] stored = raw.send(HttpRequest.newBuilder(uri(fileUrl)).build(), HttpResponse.BodyHandlers.ofByteArray()).body();
        assertThat(stored).isEqualTo(song);
    }

    @Test
    void chunksMayArriveTogetherAndInAnyOrder() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        byte[] song = audio("wav", 2_000_000); // eight chunks
        String uploadId = (String) start(host, code, Map.of("filename", "long.wav", "size", song.length)).body().get("uploadId");

        ExecutorService pool = Executors.newFixedThreadPool(3);
        List<Future<Answer>> sent = new ArrayList<>();
        try {
            for (int index : List.of(7, 3, 0, 5, 1, 6, 2, 4)) {
                sent.add(pool.submit(() -> chunk(host, code, uploadId, index, slice(song, index), true)));
            }
            for (Future<Answer> answer : sent) {
                assertThat(answer.get().status()).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }

        Map<String, Object> music = map(status(host, code, uploadId).body().get("music"));
        AudioFile record = audioFiles.findById(UUID.fromString((String) queue(music).get(0).get("id"))).orElseThrow();
        assertThat(record.getSha256()).isEqualTo(sha256Hex(song));
    }

    @Test
    void somethingThatIsNotAudioIsRefusedAtItsFirstChunk() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        byte[] page = new byte[300_000];
        byte[] html = "<!doctype html><script>alert(1)</script>".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(html, 0, page, 0, html.length);
        String uploadId = (String) start(host, code, Map.of("filename", "song.mp3", "size", page.length)).body().get("uploadId");

        Answer refused = chunk(host, code, uploadId, 0, slice(page, 0), true);

        assertThat(refused.status()).isEqualTo(400);
        assertThat((String) refused.body().get("detail")).startsWith("Unsupported file. Upload an MP3");
    }

    @Test
    void namesSizesAndRoomsAreCheckedBeforeAnythingIsSent() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        String hostOnly = createRoom(host.token(), Map.of("name", "Mine", "type", "MUSIC", "playbackControl", "HOST_ONLY"));
        joinRoom(member.token(), hostOnly);
        String videoRoom = createRoom(host.token(), Map.of("name", "Films"));

        assertThat(start(host, code, Map.of("filename", "movie.mp4", "size", 1000)).body().get("detail"))
                .asString().startsWith("Unsupported file");
        Answer tooLarge = start(host, code, Map.of("filename", "huge.flac", "size", 4_000_000));
        assertThat(tooLarge.status()).isEqualTo(413);
        assertThat(tooLarge.body().get("detail")).asString().isEqualTo("That file is too large. The limit is 3 MB.");
        assertThat(start(member, hostOnly, Map.of("filename", "a.mp3", "size", 1000)).status()).isEqualTo(403);
        assertThat(start(host, videoRoom, Map.of("filename", "a.mp3", "size", 1000)).status()).isEqualTo(409);
        assertThat(start(host, code, Map.of("filename", "a.mp3", "size", 1000, "durationMs", -5)).status()).isEqualTo(400);
    }

    @Test
    void startingTheSameFileAgainContinuesTheUploadAlreadyUnderWay() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        Map<String, Object> file = Map.of("filename", "same.flac", "size", 300_000);

        String first = (String) start(host, code, file).body().get("uploadId");
        String second = (String) start(host, code, file).body().get("uploadId");

        assertThat(second).isEqualTo(first);
    }

    @Test
    void aSongUploadIsOnlyEverSeenThroughTheMusicEndpoints() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String uploadId = (String) start(host, code, Map.of("filename", "a.mp3", "size", 300_000)).body().get("uploadId");

        Answer asVideo = send(HttpRequest.newBuilder(uri("/api/rooms/" + code + "/video/upload/" + uploadId))
                .header("Authorization", "Bearer " + host.token()).GET());

        assertThat(asVideo.status()).isEqualTo(404);
    }

    @Test
    void aCancelledUploadIsGone() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        byte[] song = audio("mp3", 400_000);
        String uploadId = (String) start(host, code, Map.of("filename", "a.mp3", "size", song.length)).body().get("uploadId");
        chunk(host, code, uploadId, 0, slice(song, 0), true);

        int cancelled = send(HttpRequest.newBuilder(uri("/api/rooms/" + code + "/music/upload/" + uploadId))
                .header("Authorization", "Bearer " + host.token()).DELETE()).status();

        assertThat(cancelled).isEqualTo(204);
        assertThat(status(host, code, uploadId).status()).isEqualTo(404);
        assertThat(queue(map(getRoom(host.token(), code).get("music")))).isEmpty();
    }

    @Test
    void theRoomClosingDeletesItsSongsAndMarksThemDeleted() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        Map<String, Object> music = upload(host, code, "bye.mp3", audio("mp3", 300_000));
        String id = (String) queue(music).get(0).get("id");
        String fileUrl = (String) map(queue(music).get(0).get("source")).get("url");
        Path stored = Path.of("target/test-music-uploads", code, id + ".mp3");
        assertThat(stored).exists();

        leaveRoom(host.token(), code); // the host leaving closes the room

        assertThat(stored).doesNotExist();
        // The record is marked on a thread of its own, a moment later: the room never waits for the database
        long deadline = System.currentTimeMillis() + 5_000;
        while (audioFiles.findById(UUID.fromString(id)).orElseThrow().getDeletedAt() == null
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(audioFiles.findById(UUID.fromString(id)).orElseThrow().getDeletedAt()).isNotNull();
        int status = raw.send(HttpRequest.newBuilder(uri(fileUrl)).build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
        assertThat(status).isEqualTo(404);
    }

    @Test
    void removingAnUploadedSongFromTheQueueDeletesItsFile() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        Map<String, Object> music = upload(host, code, "gone.mp3", audio("mp3", 300_000));
        String id = (String) queue(music).get(0).get("id");
        String fileUrl = (String) map(queue(music).get(0).get("source")).get("url");
        Path stored = Path.of("target/test-music-uploads", code, id + ".mp3");
        assertThat(stored).exists();

        exchange(org.springframework.http.HttpMethod.DELETE, "/api/rooms/" + code + "/music/queue/" + id,
                host.token(), null);

        assertThat(stored).doesNotExist();
        assertThat(audioFiles.findById(UUID.fromString(id)).orElseThrow().getDeletedAt()).isNotNull();
        int status = raw.send(HttpRequest.newBuilder(uri(fileUrl)).build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
        assertThat(status).isEqualTo(404);
    }

    @Test
    void aFileIdFromAnotherRoomIsNotFound() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String other = musicRoom(host);
        Map<String, Object> music = upload(host, code, "mine.mp3", audio("mp3", 300_000));
        String id = (String) queue(music).get(0).get("id");

        int status = raw.send(HttpRequest.newBuilder(uri("/api/rooms/" + other + "/music/file/" + id)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();

        assertThat(status).isEqualTo(404);
    }

    // ---- helpers ------------------------------------------------------------------------------

    private String musicRoom(Guest host) {
        return createRoom(host.token(), Map.of("name", "Listening party", "type", "MUSIC"));
    }

    /** Uploads a whole file, every chunk with its digest, and returns the room's music. */
    private Map<String, Object> upload(Guest who, String code, String filename, byte[] bytes) throws Exception {
        Answer started = start(who, code, Map.of("filename", filename, "size", bytes.length));
        assertThat(started.status()).as(started.body().toString()).isEqualTo(200);
        String uploadId = (String) started.body().get("uploadId");
        int chunks = (bytes.length + CHUNK - 1) / CHUNK;
        Answer last = null;
        for (int index = 0; index < chunks; index++) {
            last = chunk(who, code, uploadId, index, slice(bytes, index), true);
            assertThat(last.status()).as(last.body().toString()).isEqualTo(200);
        }
        return map(last.body().get("music"));
    }

    private Answer start(Guest who, String code, Map<String, Object> request) throws Exception {
        return send(HttpRequest.newBuilder(uri("/api/rooms/" + code + "/music/upload/init"))
                .header("Authorization", "Bearer " + who.token())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request))));
    }

    private Answer chunk(Guest who, String code, String uploadId, int index, byte[] bytes, boolean withDigest)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(chunkUri(code, uploadId, index))
                .header("Authorization", "Bearer " + who.token())
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        if (withDigest) {
            request.header("Content-Digest", digestOf(bytes));
        }
        return send(request);
    }

    private Answer status(Guest who, String code, String uploadId) throws Exception {
        return send(HttpRequest.newBuilder(uri("/api/rooms/" + code + "/music/upload/" + uploadId))
                .header("Authorization", "Bearer " + who.token()).GET());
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
        return uri("/api/rooms/" + code + "/music/upload/" + uploadId + "/chunks/" + index);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static byte[] slice(byte[] bytes, int index) {
        return Arrays.copyOfRange(bytes, index * CHUNK, Math.min(bytes.length, (index + 1) * CHUNK));
    }

    /** Random bytes that start the way a file of this kind starts. */
    private static byte[] audio(String extension, int size) {
        byte[] bytes = new byte[size];
        new Random(size + extension.hashCode()).nextBytes(bytes);
        byte[] header = switch (extension) {
            case "mp3" -> "ID3\u0004\u0000".getBytes(StandardCharsets.ISO_8859_1);
            case "wav" -> "RIFF\u0000\u0000\u0000\u0000WAVE".getBytes(StandardCharsets.ISO_8859_1);
            case "flac" -> "fLaC".getBytes(StandardCharsets.ISO_8859_1);
            case "m4a" -> "\u0000\u0000\u0000\u0020ftypM4A ".getBytes(StandardCharsets.ISO_8859_1);
            case "ogg", "opus" -> "OggS".getBytes(StandardCharsets.ISO_8859_1);
            case "aac" -> new byte[] {(byte) 0xFF, (byte) 0xF1, 0x50, (byte) 0x80};
            default -> throw new IllegalArgumentException(extension);
        };
        System.arraycopy(header, 0, bytes, 0, header.length);
        return bytes;
    }

    private static String digestOf(byte[] bytes) throws Exception {
        return "sha-256=:" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes)) + ":";
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> queue(Map<String, Object> music) {
        return (List<Map<String, Object>>) music.get("queue");
    }

    static {
        try {
            Files.createDirectories(Path.of("target/test-music-uploads"));
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
