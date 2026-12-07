package com.watchparty.backend.service;

import com.watchparty.backend.config.UploadProperties;
import com.watchparty.backend.dto.UploadChunkResponse;
import com.watchparty.backend.dto.UploadInitRequest;
import com.watchparty.backend.dto.UploadInitResponse;
import com.watchparty.backend.dto.UploadStatusResponse;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.VideoFileFormat;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.storage.VideoStorage;
import com.watchparty.backend.storage.VideoStorage.SpaceReservation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.http.HttpStatus;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

/**
 * Uploads of large videos in chunks:
 * <pre>
 * POST   /api/rooms/{code}/video/upload/init                     starts one, sets the disk space aside
 * PUT    /api/rooms/{code}/video/upload/{uploadId}/chunks/{index} one chunk, as the raw request body
 * GET    /api/rooms/{code}/video/upload/{uploadId}                which chunks arrived (to resume), or the result
 * DELETE /api/rooms/{code}/video/upload/{uploadId}                gives up
 * </pre>
 * Each chunk is checked (who sends it, for which upload, its exact length) before a single byte of
 * it is read, then streamed from the request straight to its position in one part file: no chunk is
 * held in memory, and finishing is a rename, not a copy. A chunk that already arrived is not read
 * again. Only the person who started an upload can send to it, see it or cancel it.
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

    private final PlaybackService playbackService;
    private final RoomRepository roomRepository;
    private final VideoStorage videoStorage;
    private final UploadProperties properties;

    public ChunkedUploadService(PlaybackService playbackService, RoomRepository roomRepository,
                                VideoStorage videoStorage, UploadProperties properties) {
        this.playbackService = playbackService;
        this.roomRepository = roomRepository;
        this.videoStorage = videoStorage;
        this.properties = properties;
    }

    /** At startup, before any request: uploads in progress before a restart cannot be resumed. */
    @Override
    public void afterSingletonsInstantiated() {
        videoStorage.deleteAllPartFiles();
    }

    public UploadInitResponse start(UserPrincipal user, String rawCode, UploadInitRequest request) {
        String code = playbackService.authorizeControl(user, rawCode);
        long size = request.size();
        if (size <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a video file to upload");
        }
        if (size > properties.maxFileBytes()) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "That file is too large. The limit is " + describeSize(properties.maxFileBytes()) + ".");
        }
        if (!VideoFileFormat.hasKnownExtension(request.filename())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, PlaybackService.UNSUPPORTED_FILE);
        }
        long chunkSize = Math.min(Math.max(properties.chunkSize(), MIN_CHUNK_SIZE), properties.maxChunkSize());
        String uploadId = UUID.randomUUID().toString();

        UploadSession session;
        synchronized (starting) { // counting a user's uploads and adding one: together
            long inProgress = sessions.values().stream()
                    .filter(s -> s.ownerId().equals(user.id()) && s.isReceiving())
                    .count();
            if (inProgress >= properties.maxConcurrentUploads()) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "You already have " + inProgress
                        + " uploads in progress. Cancel one, or wait for it to finish.");
            }
            SpaceReservation space = videoStorage.reserve(size).orElseThrow(ChunkedUploadService::noSpace);
            Path partFile;
            try {
                partFile = videoStorage.newPartFile(uploadId);
            } catch (IOException e) {
                space.close();
                throw new UncheckedIOException("Could not start the upload", e);
            }
            session = new UploadSession(uploadId, code, user.id(), request.filename(),
                    PlaybackService.titleOr(request.title(), request.filename()), size, chunkSize, partFile,
                    space, Instant.now());
            sessions.put(uploadId, session);
        }
        log.info("Upload {} started for room {}: {} bytes in {} chunks", uploadId, code, size, session.chunkCount());
        return new UploadInitResponse(uploadId, chunkSize, session.chunkCount());
    }

    public UploadStatusResponse status(UserPrincipal user, String rawCode, String uploadId) {
        UploadSession session = find(user, rawCode, uploadId);
        if (session.state() == UploadSession.State.FAILED) {
            session.finishedAnswer(); // throws the refusal it ended with
        }
        return session.status();
    }

    /**
     * Receives chunk {@code index}: exactly {@code contentLength} bytes from {@code body}. The chunk
     * that completes the file also stores it and makes it the room's video; its answer then has the
     * room's new playback state. Sending a chunk again, also after the upload finished, is harmless.
     */
    public UploadChunkResponse receiveChunk(UserPrincipal user, String rawCode, String uploadId, int index,
                                            long contentLength, InputStream body) throws IOException {
        UploadSession session = find(user, rawCode, uploadId);
        UploadChunkResponse finished = session.finishedAnswer();
        if (finished != null) {
            return finished;
        }
        playbackService.authorizeControl(user, session.roomCode()); // the room's rules, again for every chunk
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
                writeChunk(session.partFile(), session.offsetOf(index), expected, body);
                if (index == 0) {
                    refuseIfNotAVideo(session); // no need to receive gigabytes of something else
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
            return finish(session, user, index);
        }
        return answerWhenSettled(session, index);
    }

    /** Gives up an upload: its space and part file are freed, and it no longer counts as in progress. */
    public void cancel(UserPrincipal user, String rawCode, String uploadId) {
        UploadSession session = find(user, rawCode, uploadId);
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

    // The chunk that made the file whole: check what it is, move it into place, switch the room to it
    private UploadChunkResponse finish(UploadSession session, UserPrincipal user, int index) {
        Lock finishing = session.fileLock.writeLock();
        finishing.lock(); // waits until no other chunk is being written
        try {
            VideoFileFormat format = VideoFileFormat.detect(session.filename(), readHeader(session.partFile()))
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, PlaybackService.UNSUPPORTED_FILE));
            UUID videoId = UUID.randomUUID(); // unguessable: it is the key to the video's URL
            videoStorage.store(session.roomCode(), videoId, format, session.partFile());
            session.partFileStored();
            PlaybackState state = playbackService.useUploadedVideo(user, session.roomCode(), videoId, session.title());
            UploadChunkResponse answer = new UploadChunkResponse(index, session.chunkCount(), session.size(), state);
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
                    : new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not store the uploaded video");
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

    private void refuseIfNotAVideo(UploadSession session) throws IOException {
        if (VideoFileFormat.detect(session.filename(), readHeader(session.partFile())).isEmpty()) {
            session.fail(new ResponseStatusException(HttpStatus.BAD_REQUEST, PlaybackService.UNSUPPORTED_FILE),
                    Instant.now());
        }
    }

    private void discard(UploadSession session, String why) {
        if (sessions.remove(session.uploadId(), session)) {
            log.info("Upload {} for room {} discarded: {}", session.uploadId(), session.roomCode(), why);
        }
        session.fail(new ResponseStatusException(HttpStatus.NOT_FOUND, "Upload not found"), Instant.now());
        release(session);
    }

    private boolean release(UploadSession session) {
        return session.releaseFile(videoStorage::deletePartFile, RELEASE_WAIT_MILLIS);
    }

    // The session, if it is this person's upload to this room. Anything else is "not found".
    private UploadSession find(UserPrincipal user, String rawCode, String uploadId) {
        UploadSession session = uploadId == null ? null : sessions.get(uploadId);
        String code = RoomCode.normalize(rawCode).orElse(null);
        if (session == null || !session.roomCode().equals(code) || !session.ownerId().equals(user.id())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Upload not found");
        }
        return session;
    }

    private static void writeChunk(Path file, long offset, long length, InputStream body) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            long written = 0;
            while (written < length) {
                int read = body.read(buffer, 0, (int) Math.min(buffer.length, length - written));
                if (read < 0) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The chunk ended before all its bytes arrived");
                }
                ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, read);
                while (bytes.hasRemaining()) {
                    written += channel.write(bytes, offset + written);
                }
            }
        }
    }

    private static byte[] readHeader(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer header = ByteBuffer.allocate(VideoFileFormat.HEADER_LENGTH);
            while (header.hasRemaining() && channel.read(header, header.position()) > 0) {
                // read until full or the end of the file
            }
            byte[] bytes = new byte[header.position()];
            header.flip().get(bytes);
            return bytes;
        }
    }

    static ResponseStatusException noSpace() {
        return new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "The server has no room for more videos right now");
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
