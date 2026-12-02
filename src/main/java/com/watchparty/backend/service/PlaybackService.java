package com.watchparty.backend.service;

import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.dto.PlaybackCommand;
import com.watchparty.backend.dto.SetVideoRequest;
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

import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.UUID;

/**
 * Synchronized playback. The server is the single source of truth: it stamps every change with its
 * own clock and a new version, stores it, and broadcasts the complete state to the room. Clients
 * (including the one that pressed the button) follow that state, which is what keeps everyone together.
 * <p>
 * For links and YouTube videos the server only handles the reference and never fetches or relays the
 * video. Uploaded files are stored and served back byte for byte, without re-encoding.
 */
@Service
public class PlaybackService {

    private static final String NOT_ALLOWED = "Only the host can control playback in this room";
    private static final int MAX_TITLE_LENGTH = 200;

    private final RoomRepository roomRepository;
    private final PlaybackRepository playbackRepository;
    private final VideoStorage videoStorage;
    private final RoomEventPublisher events;
    private final RoomProperties properties;

    public PlaybackService(RoomRepository roomRepository, PlaybackRepository playbackRepository,
                           VideoStorage videoStorage, RoomEventPublisher events, RoomProperties properties) {
        this.roomRepository = roomRepository;
        this.playbackRepository = playbackRepository;
        this.videoStorage = videoStorage;
        this.events = events;
        this.properties = properties;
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

    /** An uploaded video, for streaming. The room code and video id in the URL are the only key needed. */
    public StoredVideo loadUploadedVideo(String rawCode, UUID videoId) {
        return RoomCode.normalize(rawCode)
                .flatMap(code -> videoStorage.find(code, videoId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Video not found"));
    }

    /** Applies a play, pause or seek sent over the room's WebSocket connection. */
    public void apply(RoomConnection connection, PlaybackCommand command) {
        if (!connection.canControlPlayback()) {
            throw new AccessDeniedException(NOT_ALLOWED);
        }

        PlaybackState state = playbackRepository
                .update(connection.roomCode(), command.playing(), command.positionMs(), command.playbackRate(),
                        connection.userId(), System.currentTimeMillis())
                .orElseThrow(() -> new IllegalStateException("Choose a video first"));
        events.publishPlayback(connection.roomCode(), state);
    }

    /** The current state, for a client that just joined or reconnected. */
    public PlaybackState currentState(String code) {
        long now = System.currentTimeMillis();
        return playbackRepository.find(code, now).orElseGet(() -> PlaybackState.noVideo(now));
    }

    /** The caller must be in the room and allowed to control its playback. Returns the normalized room code. */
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
}
