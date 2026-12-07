package com.watchparty.backend.service;

import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.config.UploadProperties;
import com.watchparty.backend.dto.PlaybackCommand;
import com.watchparty.backend.dto.SetVideoRequest;
import com.watchparty.backend.dto.UploadChunkResponse;
import com.watchparty.backend.dto.UploadInitRequest;
import com.watchparty.backend.dto.UploadInitResponse;
import com.watchparty.backend.exception.RoomNotFoundException;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.Room;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.VideoFileFormat;
import com.watchparty.backend.model.VideoSource;
import com.watchparty.backend.model.VideoSourceType;
import com.watchparty.backend.repository.PlaybackRepository;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.storage.VideoStorage;
import com.watchparty.backend.storage.VideoStorage.StoredVideo;
import com.watchparty.backend.websocket.RoomConnection;
import com.watchparty.backend.websocket.RoomEventPublisher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Synchronized playback. The server is the single source of truth: it stamps every change with its
 * own clock and a new version, stores it, and broadcasts the complete state to the room. Clients
 * (including the one that pressed the button) follow that state, which is what keeps everyone together.
 * <p>
 * For links and YouTube videos the server only handles the reference and never fetches or relays the
 * video. Uploaded files are stored and served back byte for byte, without re-encoding; large ones go
 * there through chunked uploads that assemble on the server.
 * <p>
 * Playback commands carry the client's view of the state, including the {@code version} it last saw,
 * so a stale command (an old play, pause or seek that arrives late, for example after a reconnect) is
 * refused instead of overriding the newer state the room is already at.
 */
@Service
public class PlaybackService {

    private static final String NOT_ALLOWED = "Only the host can control playback in this room";
    private static final int MAX_TITLE_LENGTH = 200;
    private static final Duration UPLOAD_SESSION_TTL = Duration.ofHours(24);

    private final Logger log = LoggerFactory.getLogger(PlaybackService.class);

    private final RoomRepository roomRepository;
    private final PlaybackRepository playbackRepository;
    private final VideoStorage videoStorage;
    private final RoomEventPublisher events;
    private final RoomProperties properties;
    private final UploadProperties uploadProperties;

    /** In-progress chunked uploads, by session id. */
    private final Map<String, UploadSession> uploadSessions = new ConcurrentHashMap<>();
    /** Permits for the uploads a user has in progress, to keep one user from hogging the disk. */
    private final Map<String, java.util.concurrent.Semaphore> uploadPermits = new ConcurrentHashMap<>();
    /** Per-upload in-flight chunk limit, so one upload cannot flood the server with parallel chunks. */
    private final Map<String, java.util.concurrent.Semaphore> chunkPermits = new ConcurrentHashMap<>();

    public PlaybackService(RoomRepository roomRepository, PlaybackRepository playbackRepository,
                           VideoStorage videoStorage, RoomEventPublisher events, RoomProperties properties,
                           UploadProperties uploadProperties) {
        this.roomRepository = roomRepository;
        this.playbackRepository = playbackRepository;
        this.videoStorage = videoStorage;
        this.events = events;
        this.properties = properties;
        this.uploadProperties = uploadProperties;
    }

    /** Selects the video the room watches from a link (REST). Playback restarts paused at the beginning. */
    public PlaybackState setVideo(UserPrincipal user, String rawCode, SetVideoRequest request) {
        String code = authorizeControl(user, rawCode);

        VideoSource source;
        try {
            source = VideoSource.fromUrl(request.url(), request.title());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }

        PlaybackState state = selectVideo(code, source, user);
        videoStorage.deleteRoom(code); // an earlier upload is no longer being watched
        return state;
    }

    /** An uploaded video, for streaming. The room code and video id in the URL are the only key needed. */
    public StoredVideo loadUploadedVideo(String rawCode, UUID videoId) {
        return RoomCode.normalize(rawCode)
                .flatMap(code -> videoStorage.find(code, videoId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Video not found"));
    }

    /** The current state, for a client that just joined or reconnected. */
    public PlaybackState currentState(String code) {
        long now = System.currentTimeMillis();
        return playbackRepository.find(code, now).orElseGet(() -> PlaybackState.noVideo(now));
    }

    /** Applies a play, pause or seek sent over the room's WebSocket connection. */
    public void apply(RoomConnection connection, PlaybackCommand command) {
        if (!connection.canControlPlayback()) {
            throw new AccessDeniedException(NOT_ALLOWED);
        }

        PlaybackState state = playbackRepository
                .update(connection.roomCode(), command.playing(), command.positionMs(), command.playbackRate(),
                        connection.userId(), System.currentTimeMillis(), command.version())
                .orElseThrow(() -> new IllegalStateException("Choose a video first"));
        // The repository refuses commands from an older version than the room is at; it answers with
        // the state the room is already at, which is what tells a late or duplicated command apart.
        if (command.version() != null && command.version() < state.version()) {
            throw new IllegalStateException("Stale playback command: the room is at version " + state.version());
        }
        log.debug("Playback of room {} changed to playing={} positionMs={} version={} by {}",
                connection.roomCode(), command.playing(), command.positionMs(), state.version(), connection.userId());
        events.publishPlayback(connection.roomCode(), state);
    }

    /**
     * Starts a chunked upload of a video to this room. The client sends the file in chunks and the
     * server assembles them once the last one arrived; until then nothing is stored for the room.
     */
    public UploadInitResponse initUpload(UserPrincipal user, String rawCode, UploadInitRequest request) {
        String code = authorizeControl(user, rawCode);
        long size = request.size();
        if (size <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a video file to upload");
        }
        if (size > uploadProperties.maxFileBytes()) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "That file is too large. The limit is 2 GB.");
        }
        if (!hasKnownExtension(request.filename())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unsupported file. Upload an MP4, M4V, MOV, WebM, MKV or OGV video");
        }

        long chunkSize = Math.min(Math.max(uploadProperties.chunkSize(), 262_144L), uploadProperties.maxChunkSize());
        int chunkCount = (int) Math.ceil((double) size / chunkSize);
        UploadSession session = new UploadSession(UUID.randomUUID().toString(), code, request.filename(),
                request.title(), size, chunkSize, chunkCount, user.id());
        Path tmpDir = uploadTmpDir(session);
        try {
            Files.createDirectories(sessionChunkDir(session));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not create the upload folder " + tmpDir, e);
        }
        if (uploadSessions.put(session.uploadId(), session) != null) {
            deleteQuietly(tmpDir);
            throw new IllegalStateException("Upload session already exists");
        }
        if (!acquireUploadSlot(user)) {
            uploadSessions.remove(session.uploadId());
            deleteQuietly(tmpDir);
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "You are uploading videos too quickly.");
        }

        log.info("Upload started: {} for room {} ({} bytes in {} chunks of {} bytes)", session.uploadId, code,
                size, chunkCount, chunkSize);
        return new UploadInitResponse(session.uploadId, chunkSize, chunkCount);
    }

    /** Status of an in-progress chunked upload, so a client can resume after a drop. */
    public com.watchparty.backend.dto.UploadStatusResponse uploadStatus(String uploadId, UserPrincipal user) {
        UploadSession session = uploadSessions.get(uploadId);
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Upload not found");
        }
        authorizeControl(user, session.roomCode());
        return new com.watchparty.backend.dto.UploadStatusResponse(session.uploadId(), session.size(),
                session.chunkSize(), session.chunkCount(), session.receivedChunks(), session.receivedBytes(),
                session.receivedIndexes());
    }

    /**
     * Receives one chunk of a chunked upload. The upload is finalized - assembled, stored and made the
     * room's video - when the last chunk arrives.
     */
    public UploadChunkResponse uploadChunk(String uploadId, UserPrincipal user, int index, byte[] content) {
        long started = System.nanoTime();
        UploadSession session = uploadSessions.get(uploadId);
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Upload not found");
        }
        authorizeControl(user, session.roomCode()); // the room's rules, again for every chunk

        if (index < 0 || index >= session.chunkCount() || content.length != session.expectedBytes(index)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unexpected chunk " + index + " of " + session.chunkCount());
        }
        java.util.concurrent.Semaphore chunkPermit = chunkPermits.computeIfAbsent(uploadId,
                key -> new java.util.concurrent.Semaphore(uploadProperties.maxConcurrentChunksPerUpload()));
        boolean acquired = false;
        try {
            acquired = chunkPermit.tryAcquire(60, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Upload interrupted");
        }
        if (!acquired) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many chunks in flight for this upload.");
        }
        try {
            return storeChunk(session, user, index, content, started);
        } finally {
            chunkPermit.release();
        }
    }

    private UploadChunkResponse storeChunk(UploadSession session, UserPrincipal user, int index, byte[] content, long started) {
        String uploadId = session.uploadId();

        Path chunkFile = sessionChunkFile(session, index);
        try {
            Files.write(chunkFile, content);
        } catch (IOException e) {
            log.warn("Upload chunk store failed: uploadId={} room={} chunk={} bytes={}", uploadId,
                    session.roomCode(), index, content.length, e);
            throw new UncheckedIOException("Could not store the uploaded chunk", e);
        }

        boolean complete = session.receive(index, content.length, Instant.now());
        long durationMs = Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        long bytesPerSecond = (content.length * 1000L) / durationMs;
        log.info("Upload chunk received: uploadId={} room={} chunk={}/{} chunkBytes={} uploadedBytes={}/{} durationMs={} throughputBps={} complete={}",
                uploadId, session.roomCode(), index, session.chunkCount(), content.length,
                session.receivedBytes(), session.size(), durationMs, bytesPerSecond, complete);

        if (!complete) {
            return new UploadChunkResponse(index, session.receivedChunks(), session.receivedBytes(), null);
        }
        try {
            UploadChunkResponse response = finalizeUpload(session, user);
            uploadSessions.remove(session.uploadId(), session);
            chunkPermits.remove(session.uploadId());
            releaseUploadSlot(session.ownerId());
            return response;
        } catch (Exception e) {
            // The chunks did arrive, but the file did not become a video: forget it and free the permit
            uploadSessions.remove(session.uploadId(), session);
            chunkPermits.remove(session.uploadId());
            releaseUploadSlot(session.ownerId());
            deleteQuietly(uploadTmpDir(session));
            log.warn("Upload failed after final chunk: uploadId={} room={} bytes={} chunks={}", session.uploadId(),
                    session.roomCode(), session.size(), session.chunkCount(), e);
            throw e;
        }
    }

    /**
     * Assembles a completed upload, stores it, makes it the room's video and answers the chunk that
     * finished the file. Nothing is stored for the room before the last chunk arrived.
     */
    public UploadChunkResponse finalizeUpload(UploadSession session, UserPrincipal user) {
        Path tmpDir = uploadTmpDir(session);
        Path assembled = sessionChunkDir(session).resolve("assembled");
        try {
            try (java.io.OutputStream out = Files.newOutputStream(assembled)) {
                for (int index = 0; index < session.chunkCount(); index += 1) {
                    Files.copy(sessionChunkFile(session, index), out);
                }
            }
            byte[] header;
            try (InputStream in = Files.newInputStream(assembled)) {
                header = in.readNBytes(VideoFileFormat.HEADER_LENGTH);
            }
            VideoFileFormat format = VideoFileFormat.detect(session.filename(), header)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "Unsupported file. Upload an MP4, M4V, MOV, WebM, MKV or OGV video"));
            UUID videoId = UUID.randomUUID(); // unguessable: it is the key to the video's URL
            videoStorage.store(session.roomCode(), videoId, format, assembled);
            videoStorage.deleteOthers(session.roomCode(), videoId); // the room watches one video at a time
            PlaybackState state = selectVideo(session.roomCode(), new VideoSource(
                    VideoSourceType.UPLOAD,
                    "/api/rooms/" + session.roomCode() + "/video/file/" + videoId,
                    null,
                    session.title() == null || session.title().isBlank() ? titleFromFilename(session.filename()) : session.title().trim()),
                    user);
            log.info("Upload completed: uploadId={} room={} bytes={} chunks={}", session.uploadId(),
                    session.roomCode(), session.receivedBytes(), session.receivedChunks());
            deleteQuietly(tmpDir);
            return new UploadChunkResponse(session.chunkCount() - 1, session.receivedChunks(), session.receivedBytes(),
                    state);
        } catch (IOException e) {
            deleteQuietly(tmpDir);
            throw new UncheckedIOException("Could not assemble the uploaded video", e);
        }
    }

    /** Forgets uploads that went quiet, and gives back the permits their users hold. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000)
    public void cleanupUploadSessions() {
        Instant now = Instant.now();
        List<String> stale = new ArrayList<>();
        uploadSessions.forEach((id, session) -> {
            if (Duration.between(session.lastActivityAt(), now).compareTo(UPLOAD_SESSION_TTL) > 0) {
                stale.add(id);
            }
        });
        for (String id : stale) {
            UploadSession session = uploadSessions.remove(id);
            if (session != null) {
                chunkPermits.remove(id);
                deleteQuietly(uploadTmpDir(session));
                releaseUploadSlot(session.ownerId());
            }
        }
        if (!stale.isEmpty()) {
            log.info("Discarded {} upload session(s) that never finished", stale.size());
        }
    }

    private void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    // best effort, like the storage's own deletions
                }
            });
        } catch (IOException e) {
            // best effort
        }
    }

    private Path uploadTmpDir(UploadSession session) {
        return uploadProperties.dir().toAbsolutePath().normalize().resolve("tmp").resolve(session.uploadId());
    }

    private Path sessionChunkDir(UploadSession session) {
        return uploadTmpDir(session).resolve("chunks");
    }

    private Path sessionChunkFile(UploadSession session, int index) {
        return sessionChunkDir(session).resolve("chunk-" + index);
    }

    private boolean acquireUploadSlot(UserPrincipal user) {
        try {
            return uploadPermits.computeIfAbsent(user.id().toString(),
                    key -> new java.util.concurrent.Semaphore(uploadProperties.maxConcurrentUploads()))
                    .tryAcquire(60_000, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void releaseUploadSlot(UUID ownerId) {
        java.util.concurrent.Semaphore permit = uploadPermits.get(ownerId.toString());
        if (permit != null) {
            permit.release();
        }
    }

    private boolean hasKnownExtension(String filename) {
        if (filename == null) {
            return false;
        }
        String name = filename.substring(Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1);
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return Arrays.stream(VideoFileFormat.values()).anyMatch(format -> format.extension().equalsIgnoreCase(extension));
    }

    private static byte[] firstBytes(MultipartFile file) throws IOException {
        try (InputStream in = file.getInputStream()) {
            return in.readNBytes(VideoFileFormat.HEADER_LENGTH);
        }
    }

    // "C:\Videos\Holiday trip.mp4" -> "Holiday trip"
    private static String titleFromFilename(String filename) {
        if (filename == null) {
            return null;
        }
        String name = filename.substring(Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1);
        int dot = name.lastIndexOf('.');
        name = (dot > 0 ? name.substring(0, dot) : name).trim();
        if (name.isEmpty()) {
            return null;
        }
        return name.length() > MAX_TITLE_LENGTH ? name.substring(0, MAX_TITLE_LENGTH) : name;
    }

    // The caller must be in the room and allowed to control its playback. Returns the normalized room code.
    private String authorizeControl(UserPrincipal user, String rawCode) {
        String code = RoomCode.normalize(rawCode).orElseThrow(RoomNotFoundException::new);
        Room room = roomRepository.findByCode(code).orElseThrow(RoomNotFoundException::new);

        if (!roomRepository.isParticipant(code, user.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Join the room first");
        }
        if (!room.canControlPlayback(user.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_ALLOWED);
        }
        return code;
    }

    private PlaybackState selectVideo(String code, VideoSource source, UserPrincipal user) {
        PlaybackState state = playbackRepository
                .setVideo(code, source, user.id(), System.currentTimeMillis(), properties.ttl())
                .orElseThrow(RoomNotFoundException::new);
        events.publishPlayback(code, state);
        return state;
    }

    /**
     * Checks that the caller may upload a video of {@code contentLength} bytes to this room.
     * Called before the upload is read, so a refused upload is never received. Returns the normalized room code.
     */
    public String authorizeUpload(UserPrincipal user, String rawCode, long contentLength) {
        String code = authorizeControl(user, rawCode);
        if (!videoStorage.hasSpaceFor(contentLength)) {
            throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "The server has no room for more videos right now");
        }
        return code;
    }

    /**
     * Stores an uploaded video exactly as received and makes it the room's video.
     * Call {@link #authorizeUpload} first; {@code code} is the room code it returned.
     */
    public PlaybackState uploadVideo(UserPrincipal user, String code, MultipartFile file, String title) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a video file to upload");
        }
        if (title != null && title.length() > MAX_TITLE_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Title cannot exceed " + MAX_TITLE_LENGTH + " characters");
        }

        UUID videoId = UUID.randomUUID(); // unguessable: it is the key to the video's URL
        try {
            VideoFileFormat format = VideoFileFormat.detect(file.getOriginalFilename(), firstBytes(file))
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                            "Unsupported file. Upload an MP4, M4V, MOV, WebM, MKV or OGV video"));
            videoStorage.store(code, videoId, format, file);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not store the uploaded video", e);
        }

        VideoSource source = new VideoSource(
                VideoSourceType.UPLOAD,
                "/api/rooms/" + code + "/video/file/" + videoId,
                null,
                title == null || title.isBlank() ? titleFromFilename(file.getOriginalFilename()) : title.trim());

        try {
            PlaybackState state = selectVideo(code, source, user);
            videoStorage.deleteOthers(code, videoId); // the room watches one video at a time
            return state;
        } catch (RoomNotFoundException e) {
            videoStorage.deleteRoom(code); // the room closed while the file was uploading
            throw e;
        }
    }
}
