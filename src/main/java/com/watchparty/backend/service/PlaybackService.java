package com.watchparty.backend.service;

import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.config.UploadProperties;
import com.watchparty.backend.dto.PlaybackCommand;
import com.watchparty.backend.dto.SetVideoRequest;
import com.watchparty.backend.exception.RoomActionRefusedException;
import com.watchparty.backend.exception.RoomNotFoundException;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.Room;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.RoomType;
import com.watchparty.backend.model.TrackProvider;
import com.watchparty.backend.model.VideoFileFormat;
import com.watchparty.backend.model.VideoSource;
import com.watchparty.backend.model.VideoSourceType;
import com.watchparty.backend.repository.PlaybackRepository;
import com.watchparty.backend.repository.PlaybackRepository.PlaybackUpdate;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.service.MusicLinkResolver.MusicLink;
import com.watchparty.backend.storage.MediaStorage;
import com.watchparty.backend.storage.MediaStorage.SpaceReservation;
import com.watchparty.backend.storage.MediaStorage.StoredVideo;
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
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Synchronized playback. The server is the single source of truth: it stamps every change with its
 * own clock and a new version, stores it, and broadcasts the complete state to the room. Clients
 * (including the one that pressed the button) follow that state, which is what keeps everyone together.
 * <p>
 * For links and YouTube videos the server only handles the reference and never fetches or relays the
 * video. Uploaded files are stored and served back byte for byte, without re-encoding (large ones
 * arrive in chunks, see {@link ChunkedUploadService}).
 * <p>
 * Playback commands may carry the {@code version} of the state the client acted from. A command made
 * from an older state is refused when someone else changed the room since, so a late play, pause or
 * seek cannot undo what another person just did.
 */
@Service
public class PlaybackService {

    private static final String NOT_ALLOWED = "Only the host can control playback in this room";
    static final String MUSIC_ROOM = "This is a music room: it plays songs, not videos";
    static final String UNSUPPORTED_FILE = "Unsupported file. Upload an MP4, M4V, MOV, WebM, MKV or OGV video";
    static final int MAX_TITLE_LENGTH = 200;
    private static final String FILE_PATH = "/video/file/";
    // The file names streaming servers give every stream's playlist: they say nothing about the video
    private static final Set<String> GENERIC_STREAM_NAMES = Set.of("master", "index", "playlist", "manifest",
            "chunklist", "prog_index", "stream", "live", "main", "media", "video");

    private final Logger log = LoggerFactory.getLogger(PlaybackService.class);

    private final RoomRepository roomRepository;
    private final PlaybackRepository playbackRepository;
    private final MediaStorage mediaStorage;
    private final RoomEventPublisher events;
    private final RoomProperties properties;
    private final UploadProperties uploadProperties;
    private final TrackMetadataService trackMetadata;

    // Changing a room's video (select the new one, delete the one it replaces) happens one change at a
    // time per room. Striped, so memory does not grow with the number of rooms there ever were.
    private final ReentrantLock[] videoChangeLocks = new ReentrantLock[64];

    public PlaybackService(RoomRepository roomRepository, PlaybackRepository playbackRepository,
                           MediaStorage mediaStorage, RoomEventPublisher events, RoomProperties properties,
                           UploadProperties uploadProperties, TrackMetadataService trackMetadata) {
        this.roomRepository = roomRepository;
        this.playbackRepository = playbackRepository;
        this.mediaStorage = mediaStorage;
        this.events = events;
        this.properties = properties;
        this.uploadProperties = uploadProperties;
        this.trackMetadata = trackMetadata;
        for (int i = 0; i < videoChangeLocks.length; i++) {
            videoChangeLocks[i] = new ReentrantLock();
        }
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
        // Asked before the room's change lock is taken: a slow provider delays only this request
        return changeVideo(code, titled(source), null, user);
    }

    /**
     * A link chosen without a title gets one, so the room is not left watching a nameless video:
     * a YouTube video's own title (YouTube's keyless oEmbed, cached like a song's details), or a
     * file's name. A stream's generic file name ("master.m3u8") is no title: the video then has none.
     */
    private VideoSource titled(VideoSource source) {
        if (source.title() != null) {
            return source;
        }
        String title = switch (source.type()) {
            // Not reachable or not found: "YouTube video", the provider's fallback
            case YOUTUBE -> trackMetadata.lookup(
                    new MusicLink(TrackProvider.YOUTUBE, source.url(), source.videoId(), null)).details().title();
            case DIRECT_URL -> titleFromLink(source.url());
            default -> null;
        };
        return title == null ? source : new VideoSource(source.type(), source.url(), source.videoId(), title);
    }

    /** A direct link's file name as a title ("…/Holiday%20trip.mp4" -> "Holiday trip"), unless it is generic. */
    static String titleFromLink(String url) {
        String name = TrackMetadataService.titleFromFile(url);
        return name == null || GENERIC_STREAM_NAMES.contains(name.toLowerCase(Locale.ROOT)) ? null : name;
    }

    /** An uploaded video, for streaming. The room code and video id in the URL are the only key needed. */
    public StoredVideo loadUploadedVideo(String rawCode, UUID videoId) {
        return RoomCode.normalize(rawCode)
                .flatMap(code -> mediaStorage.find(code, videoId))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Video not found"));
    }

    /** The current state, for a client that just joined or reconnected. */
    public PlaybackState currentState(String code) {
        long now = System.currentTimeMillis();
        return playbackRepository.find(code, now).orElseGet(() -> PlaybackState.noVideo(now));
    }

    /** Applies a play, pause or seek sent over the room's WebSocket connection. */
    public void apply(RoomConnection connection, PlaybackCommand command) {
        if (connection.roomType() != RoomType.VIDEO) {
            throw new RoomActionRefusedException(MUSIC_ROOM);
        }
        if (!connection.canControlPlayback()) {
            throw new AccessDeniedException(NOT_ALLOWED);
        }

        PlaybackUpdate update = playbackRepository
                .update(connection.roomCode(), command.playing(), command.positionMs(), command.playbackRate(),
                        connection.userId(), System.currentTimeMillis(), command.version())
                .orElseThrow(() -> new RoomActionRefusedException("Choose a video first"));
        if (!update.applied()) {
            // Made from an older state than someone else's newer change: that change stands, and the
            // sender follows it (they received it as a broadcast)
            log.debug("Stale playback command for room {} from {}: version {}, room at {}",
                    connection.roomCode(), connection.userId(), command.version(), update.state().version());
            throw new RoomActionRefusedException("Someone else changed the playback at the same moment.");
        }
        events.publishPlayback(connection.roomCode(), update.state());
    }

    /**
     * What a single-request upload needs before its file is read: permission, and disk space set
     * aside for it. Close it once the upload is done or refused.
     */
    public record UploadAuthorization(String roomCode, SpaceReservation space) implements AutoCloseable {
        @Override
        public void close() {
            space.close();
        }
    }

    /**
     * Checks that the caller may upload a video of {@code contentLength} bytes to this room, and sets
     * the space aside. Called before the upload is read, so a refused upload is never received.
     * A request that does not say its length counts as the largest file allowed.
     */
    public UploadAuthorization authorizeUpload(UserPrincipal user, String rawCode, long contentLength) {
        String code = authorizeControl(user, rawCode);
        long expected = contentLength < 0 ? uploadProperties.maxFileBytes() : contentLength;
        SpaceReservation space = mediaStorage.reserve(expected).orElseThrow(ChunkedUploadService::noSpace);
        return new UploadAuthorization(code, space);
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
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, UNSUPPORTED_FILE));
            mediaStorage.store(code, videoId, format, file);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not store the uploaded video", e);
        }
        return useUploadedVideo(user, code, videoId, titleOr(title, file.getOriginalFilename()));
    }

    /**
     * Makes a stored upload the room's video. If that fails (the room closed meanwhile), the stored
     * file is deleted again.
     */
    PlaybackState useUploadedVideo(UserPrincipal user, String code, UUID videoId, String title) {
        VideoSource source = new VideoSource(VideoSourceType.UPLOAD, "/api/rooms/" + code + FILE_PATH + videoId,
                null, title);
        try {
            return changeVideo(code, source, videoId, user);
        } catch (RuntimeException e) {
            mediaStorage.delete(code, videoId);
            throw e;
        }
    }

    /**
     * Switches the room to another video, then deletes the upload it replaces (if it was one).
     * One switch at a time per room, and only after the switch succeeded: the room never points at a
     * deleted file, and an upload that another change is just storing is never deleted under it.
     */
    private PlaybackState changeVideo(String code, VideoSource source, UUID newUploadId, UserPrincipal user) {
        ReentrantLock lock = videoChangeLocks[Math.floorMod(code.hashCode(), videoChangeLocks.length)];
        lock.lock();
        try {
            Optional<UUID> replaced = playbackRepository.find(code, System.currentTimeMillis())
                    .flatMap(state -> uploadedVideoId(state.source()));
            PlaybackState state = playbackRepository
                    .setVideo(code, source, user.id(), System.currentTimeMillis(), properties.ttl())
                    .orElseThrow(RoomNotFoundException::new);
            replaced.filter(id -> !id.equals(newUploadId)).ifPresent(id -> mediaStorage.delete(code, id));
            events.publishPlayback(code, state);
            return state;
        } finally {
            lock.unlock();
        }
    }

    private static Optional<UUID> uploadedVideoId(VideoSource source) {
        if (source == null || source.type() != VideoSourceType.UPLOAD || source.url() == null) {
            return Optional.empty();
        }
        int at = source.url().lastIndexOf(FILE_PATH);
        try {
            return at < 0 ? Optional.empty() : Optional.of(UUID.fromString(source.url().substring(at + FILE_PATH.length())));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * The caller must be in the room, the room must be a video room, and the caller must be allowed to
     * control its playback. Returns the normalized room code.
     */
    public String authorizeControl(UserPrincipal user, String rawCode) {
        String code = RoomCode.normalize(rawCode).orElseThrow(RoomNotFoundException::new);
        Room room = roomRepository.findByCode(code).orElseThrow(RoomNotFoundException::new);

        if (!roomRepository.isParticipant(code, user.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Join the room first");
        }
        if (room.type() != RoomType.VIDEO) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, MUSIC_ROOM);
        }
        if (!room.canControlPlayback(user.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_ALLOWED);
        }
        return code;
    }

    /** The title given, or one made from the file name ("C:\Videos\Holiday trip.mp4" -> "Holiday trip"). */
    static String titleOr(String title, String filename) {
        if (title != null && !title.isBlank()) {
            return title.trim();
        }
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

    private static byte[] firstBytes(MultipartFile file) throws IOException {
        try (InputStream in = file.getInputStream()) {
            return in.readNBytes(VideoFileFormat.HEADER_LENGTH);
        }
    }
}
