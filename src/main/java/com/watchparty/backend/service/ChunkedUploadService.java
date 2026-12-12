package com.watchparty.backend.service;

import com.watchparty.backend.config.UploadProperties;
import com.watchparty.backend.dto.UploadChunkResponse;
import com.watchparty.backend.dto.UploadInitRequest;
import com.watchparty.backend.dto.UploadInitResponse;
import com.watchparty.backend.dto.UploadStatusResponse;
import com.watchparty.backend.model.AudioFileFormat;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.VideoFileFormat;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.storage.MediaStorage;
import com.watchparty.backend.storage.MediaStorage.SpaceReservation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

/**
 * Uploads of large files in chunks, for a video room's video and a music room's song alike (what
 * becomes of the file is up to its {@link UploadTarget}):
 * <pre>
 * POST   /api/rooms/{code}/video/upload/init                     starts one, sets the disk space aside
 * PUT    /api/rooms/{code}/video/upload/{uploadId}/chunks/{index} one chunk, as the raw request body
 * GET    /api/rooms/{code}/video/upload/{uploadId}                which chunks arrived (to resume), or the result
 * DELETE /api/rooms/{code}/video/upload/{uploadId}                gives up
 * </pre>
 * (and the same under {@code /music/upload} for songs). Each chunk is checked (who sends it, for
 * which upload, its exact length) before a single byte of it is read, then streamed from the request
 * straight to its position in one part file: no chunk is held in memory, and finishing is a rename,
 * not a copy. A chunk that already arrived is not read again. Only the person who started an upload
 * can send to it, see it or cancel it, and only through the endpoints of its kind.
 * <p>
 * A chunk may carry its SHA-256 in a {@code Content-Digest: sha-256=:<base64>:} header (RFC 9530).
 * The digest of what arrived is worked out while it is written; a chunk that does not match is not
 * counted, and the answer ({@code 400}, {@code code: CHUNK_DIGEST_MISMATCH}) tells the client to send
 * it again. So every byte of the stored file is what the person's browser read from their file.
 * <p>
 * Uploads in progress live in this server's memory (like the rest of the app, it runs as one
 * instance). A restart forgets them and deletes their part files; so do the room closing, and an
 * hour without a chunk.
 */
@Service
public class ChunkedUploadService implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(ChunkedUploadService.class);

    /** How long a finished upload remembers its answer, for a client that did not get it. */
    static final Duration FINISHED_KEPT_FOR = Duration.ofMinutes(10);
    private static final long MIN_CHUNK_SIZE = 256 * 1024;
    private static final int COPY_BUFFER_BYTES = 64 * 1024;
    // How long giving up waits for a chunk that is still being written before leaving it to the cleanup
    private static final long RELEASE_WAIT_MILLIS = 2_000;

    private final Map<String, UploadSession> sessions = new ConcurrentHashMap<>();
    private final Object starting = new Object();

    /** The answer's {@code code} when a chunk's bytes did not match its Content-Digest. */
    public static final String CHUNK_DIGEST_MISMATCH = "CHUNK_DIGEST_MISMATCH";
    // sha-256=:<base64>: among the digests of a Content-Digest header
    private static final Pattern SHA_256 = Pattern.compile("(?:^|,)\\s*sha-256\\s*=\\s*:([A-Za-z0-9+/=]+):",
            Pattern.CASE_INSENSITIVE);
    /** Enough of a file's start to tell any supported video or audio format from it. */
    static final int HEADER_LENGTH = Math.max(VideoFileFormat.HEADER_LENGTH, AudioFileFormat.HEADER_LENGTH);

    private final Map<UploadKind, UploadTarget> targets = new EnumMap<>(UploadKind.class);
    private final RoomRepository roomRepository;
    private final MediaStorage mediaStorage;
    private final UploadProperties properties;

    ChunkedUploadService(List<UploadTarget> targets, RoomRepository roomRepository, MediaStorage mediaStorage,
                         UploadProperties properties) {
        targets.forEach(target -> this.targets.put(target.kind(), target));
        this.roomRepository = roomRepository;
        this.mediaStorage = mediaStorage;
        this.properties = properties;
    }

    /** At startup, before any request: uploads in progress before a restart cannot be resumed. */
    @Override
    public void afterSingletonsInstantiated() {
        mediaStorage.deleteAllPartFiles();
    }

    /** Starts a video upload (as before songs existed). */
    public UploadInitResponse start(UserPrincipal user, String rawCode, UploadInitRequest request) {
        return start(user, rawCode, request, UploadKind.VIDEO);
    }

    public UploadInitResponse start(UserPrincipal user, String rawCode, UploadInitRequest request, UploadKind kind) {
        UploadTarget target = targets.get(kind);
        String code = target.authorize(user, rawCode);
        long size = request.size();
        if (size <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    kind == UploadKind.SONG ? "Choose an audio file to upload" : "Choose a video file to upload");
        }
        if (size > target.maxFileBytes()) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "That file is too large. The limit is " + describeSize(target.maxFileBytes()) + ".");
        }
        if (!target.hasKnownExtension(request.filename())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, target.unsupportedMessage());
        }
        target.checkRoom(code, size);
        long chunkSize = Math.min(Math.max(properties.chunkSize(), MIN_CHUNK_SIZE), properties.maxChunkSize());
        String uploadId = UUID.randomUUID().toString();
        UploadTarget.Details details = new UploadTarget.Details(
                PlaybackService.titleOr(request.title(), request.filename()),
                request.artist() == null || request.artist().isBlank() ? null : request.artist().trim(),
                request.album() == null || request.album().isBlank() ? null : request.album().trim(),
                request.durationMs());

        UploadSession session;
        synchronized (starting) { // counting a user's uploads and adding one: together
            if (target.sameFileIsSameUpload()) {
                // The same file started again (a second click, another tab): the upload already under way
                UploadSession same = sessions.values().stream()
                        .filter(s -> s.kind() == kind && s.isReceiving() && s.ownerId().equals(user.id())
                                && s.roomCode().equals(code) && s.filename().equals(request.filename())
                                && s.size() == size)
                        .findFirst().orElse(null);
                if (same != null) {
                    return new UploadInitResponse(same.uploadId(), same.chunkSize(), same.chunkCount());
                }
            }
            long inProgress = sessions.values().stream()
                    .filter(s -> s.ownerId().equals(user.id()) && s.isReceiving())
                    .count();
            if (inProgress >= properties.maxConcurrentUploads()) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "You already have " + inProgress
                        + " uploads in progress. Cancel one, or wait for it to finish.");
            }
            SpaceReservation space = mediaStorage.reserve(size).orElseThrow(ChunkedUploadService::noSpace);
            Path partFile;
            try {
                partFile = mediaStorage.newPartFile(uploadId);
            } catch (IOException e) {
                space.close();
                throw new UncheckedIOException("Could not start the upload", e);
            }
            session = new UploadSession(uploadId, kind, code, user.id(), request.filename(), details, size,
                    chunkSize, partFile, space, Instant.now());
            sessions.put(uploadId, session);
        }
        log.info("Upload {} ({}) started for room {}: {} bytes in {} chunks", uploadId, kind, code, size,
                session.chunkCount());
        return new UploadInitResponse(uploadId, chunkSize, session.chunkCount());
    }

    public UploadStatusResponse status(UserPrincipal user, String rawCode, String uploadId) {
        return status(user, rawCode, uploadId, UploadKind.VIDEO);
    }

    public UploadStatusResponse status(UserPrincipal user, String rawCode, String uploadId, UploadKind kind) {
        UploadSession session = find(user, rawCode, uploadId, kind);
        if (session.state() == UploadSession.State.FAILED) {
            session.finishedAnswer(); // throws the refusal it ended with
        }
        return session.status();
    }

    /** Receives a chunk of a video upload (as before songs existed). */
    public UploadChunkResponse receiveChunk(UserPrincipal user, String rawCode, String uploadId, int index,
                                            long contentLength, InputStream body) throws IOException {
        return receiveChunk(user, rawCode, uploadId, index, contentLength, null, body, UploadKind.VIDEO);
    }

    /**
     * Receives chunk {@code index}: exactly {@code contentLength} bytes from {@code body}. The chunk
     * that completes the file also hands it to its target (it becomes the room's video, or a song in
     * the queue); its answer then has what that did to the room. Sending a chunk again, also after the
     * upload finished, is harmless.
     *
     * @param contentDigest the request's Content-Digest header, or null: when it has a SHA-256, the
     *                      bytes that arrived must match it
     */
    public UploadChunkResponse receiveChunk(UserPrincipal user, String rawCode, String uploadId, int index,
                                            long contentLength, String contentDigest, InputStream body,
                                            UploadKind kind) throws IOException {
        UploadSession session = find(user, rawCode, uploadId, kind);
        UploadTarget target = targets.get(kind);
        UploadChunkResponse finished = session.finishedAnswer();
        if (finished != null) {
            return finished;
        }
        target.authorize(user, session.roomCode()); // the room's rules, again for every chunk
        byte[] expectedDigest = sha256Of(contentDigest);
        if (index < 0 || index >= session.chunkCount()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "This upload has chunks 0 to " + (session.chunkCount() - 1) + ", not " + index);
        }
        long expected = session.expectedBytes(index);
        if (contentLength < 0) {
            throw new ResponseStatusException(HttpStatus.LENGTH_REQUIRED, "Send the chunk's length");
        }
        if (contentLength != expected) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Chunk " + index + " must be " + expected + " bytes, not " + contentLength);
        }
        if (session.hasChunk(index)) {
            return answerWhenSettled(session, index); // already here: nothing to read
        }
        if (!session.tryBeginChunk(properties.maxConcurrentChunksPerUpload(), Instant.now())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many chunks of this upload at once.");
        }

        boolean madeWhole;
        Lock writing = session.fileLock.readLock();
        writing.lock();
        try {
            if (!session.isReceiving()) {
                madeWhole = false; // finished or given up while this request waited
            } else {
                byte[] arrived = writeChunk(session.partFile(), session.offsetOf(index), expected, body,
                        expectedDigest != null);
                if (expectedDigest != null && !MessageDigest.isEqual(expectedDigest, arrived)) {
                    // Not counted: the client sends it again, and its bytes are written over these
                    throw digestMismatch(index);
                }
                if (index == 0) {
                    refuseIfWrongKind(target, session); // no need to receive gigabytes of something else
                }
                madeWhole = session.receive(index, Instant.now());
            }
        } finally {
            writing.unlock();
            session.endChunk(Instant.now());
        }
        if (session.state() == UploadSession.State.FAILED) {
            release(session);
            return session.finishedAnswer(); // throws
        }
        if (madeWhole) {
            return finish(target, session, user, index);
        }
        return answerWhenSettled(session, index);
    }

    /** Gives up a video upload (as before songs existed). */
    public void cancel(UserPrincipal user, String rawCode, String uploadId) {
        cancel(user, rawCode, uploadId, UploadKind.VIDEO);
    }

    /** Gives up an upload: its space and part file are freed, and it no longer counts as in progress. */
    public void cancel(UserPrincipal user, String rawCode, String uploadId, UploadKind kind) {
        UploadSession session = find(user, rawCode, uploadId, kind);
        if (session.state() == UploadSession.State.COMPLETED) {
            return; // nothing left to give up
        }
        discard(session, "cancelled");
    }

    /** The room closed: its uploads in progress go too. */
    public void discardRoom(String code) {
        sessions.values().stream()
                .filter(session -> session.roomCode().equals(code))
                .forEach(session -> discard(session, "its room closed"));
    }

    /**
     * Forgets uploads that went quiet or whose room is gone, finished uploads after a while, and
     * deletes part files that could not be deleted earlier.
     */
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    public void removeStaleUploads() {
        Instant now = Instant.now();
        for (UploadSession session : List.copyOf(sessions.values())) {
            if (session.isReceiving()) {
                if (session.lastActivityAt().plus(properties.idleTimeout()).isBefore(now)) {
                    discard(session, "nothing arrived for " + properties.idleTimeout().toMinutes() + " minutes");
                } else if (!roomRepository.exists(session.roomCode())) {
                    discard(session, "its room closed");
                }
            } else if (session.finishedAt() != null && session.finishedAt().plus(FINISHED_KEPT_FOR).isBefore(now)) {
                if (session.partFileReleased() || release(session)) {
                    sessions.remove(session.uploadId(), session);
                }
            } else if (!session.partFileReleased() && session.state() != UploadSession.State.FINISHING) {
                release(session);
            }
        }
    }

    // The chunk that made the file whole: its target checks it, stores it and puts it in the room
    private UploadChunkResponse finish(UploadTarget target, UploadSession session, UserPrincipal user, int index) {
        Lock finishing = session.fileLock.writeLock();
        finishing.lock(); // waits until no other chunk is being written
        try {
            UploadTarget.Completion completion = target.complete(user, session);
            UploadChunkResponse answer = new UploadChunkResponse(index, session.chunkCount(), session.size(),
                    completion.playback(), completion.music());
            session.complete(answer, Instant.now());
            log.info("Upload {} completed for room {}: {} bytes", session.uploadId(), session.roomCode(), session.size());
            return answer;
        } catch (ResponseStatusException e) {
            session.fail(e, Instant.now());
            release(session);
            throw e;
        } catch (IOException | RuntimeException e) {
            ResponseStatusException failure = e instanceof com.watchparty.backend.exception.RoomNotFoundException gone
                    ? new ResponseStatusException(HttpStatus.NOT_FOUND, gone.getMessage())
                    : new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not store the uploaded file");
            session.fail(failure, Instant.now());
            release(session);
            log.warn("Upload {} for room {} could not be finished", session.uploadId(), session.roomCode(), e);
            throw failure;
        } finally {
            finishing.unlock();
        }
    }

    // A chunk that is already here. If the file is being finished right now, wait for that and give its answer.
    private UploadChunkResponse answerWhenSettled(UploadSession session, int index) {
        if (session.state() == UploadSession.State.FINISHING) {
            Lock waiting = session.fileLock.readLock();
            waiting.lock(); // the finishing chunk holds the write lock until it is done
            waiting.unlock();
        }
        UploadChunkResponse finished = session.finishedAnswer();
        return finished != null ? finished : session.progress(index);
    }

    private static void refuseIfWrongKind(UploadTarget target, UploadSession session) throws IOException {
        if (!target.looksRight(session.filename(), readHeader(session.partFile()))) {
            session.fail(new ResponseStatusException(HttpStatus.BAD_REQUEST, target.unsupportedMessage()),
                    Instant.now());
        }
    }

    /** The SHA-256 in a Content-Digest header; null without one. */
    static byte[] sha256Of(String contentDigest) {
        if (contentDigest == null || contentDigest.isBlank()) {
            return null;
        }
        Matcher sha = SHA_256.matcher(contentDigest);
        if (!sha.find()) {
            return null; // only other algorithms: nothing this server checks
        }
        try {
            byte[] digest = Base64.getDecoder().decode(sha.group(1));
            if (digest.length == 32) {
                return digest;
            }
        } catch (IllegalArgumentException e) {
            // reported below
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The chunk's Content-Digest is not a SHA-256");
    }

    private static ErrorResponseException digestMismatch(int index) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                "Chunk " + index + " arrived damaged. Send it again.");
        problem.setProperty("code", CHUNK_DIGEST_MISMATCH);
        return new ErrorResponseException(HttpStatus.BAD_REQUEST, problem, null);
    }

    private void discard(UploadSession session, String why) {
        if (sessions.remove(session.uploadId(), session)) {
            log.info("Upload {} for room {} discarded: {}", session.uploadId(), session.roomCode(), why);
        }
        session.fail(new ResponseStatusException(HttpStatus.NOT_FOUND, "Upload not found"), Instant.now());
        release(session);
    }

    private boolean release(UploadSession session) {
        return session.releaseFile(mediaStorage::deletePartFile, RELEASE_WAIT_MILLIS);
    }

    // The session, if it is this person's upload of this kind to this room. Anything else is "not found".
    private UploadSession find(UserPrincipal user, String rawCode, String uploadId, UploadKind kind) {
        UploadSession session = uploadId == null ? null : sessions.get(uploadId);
        String code = RoomCode.normalize(rawCode).orElse(null);
        if (session == null || session.kind() != kind || !session.roomCode().equals(code)
                || !session.ownerId().equals(user.id())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Upload not found");
        }
        return session;
    }

    /**
     * Streams {@code length} bytes from {@code body} to {@code offset} in the file. With {@code digest},
     * returns the SHA-256 of what was written (worked out on the way: still never held in memory).
     */
    private static byte[] writeChunk(Path file, long offset, long length, InputStream body, boolean digest)
            throws IOException {
        MessageDigest sha256 = digest ? newSha256() : null;
        InputStream in = digest ? new DigestInputStream(body, sha256) : body;
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            long written = 0;
            while (written < length) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, length - written));
                if (read < 0) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The chunk ended before all its bytes arrived");
                }
                ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, read);
                while (bytes.hasRemaining()) {
                    written += channel.write(bytes, offset + written);
                }
            }
        }
        return sha256 == null ? null : sha256.digest();
    }

    static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime has SHA-256", e);
        }
    }

    static byte[] readHeader(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer header = ByteBuffer.allocate(HEADER_LENGTH);
            while (header.hasRemaining() && channel.read(header, header.position()) > 0) {
                // read until full or the end of the file
            }
            byte[] bytes = new byte[header.position()];
            header.flip().get(bytes);
            return bytes;
        }
    }

    static ResponseStatusException noSpace() {
        return new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "The server has no room for more uploads right now");
    }

    // 2147483648 -> "2 GB"; 524288000 -> "500 MB"
    static String describeSize(long bytes) {
        double gb = bytes / (1024.0 * 1024 * 1024);
        if (gb >= 1) {
            return (gb == Math.floor(gb) ? String.valueOf((long) gb) : String.format(Locale.ROOT, "%.1f", gb)) + " GB";
        }
        return Math.round(bytes / (1024.0 * 1024)) + " MB";
    }
}
