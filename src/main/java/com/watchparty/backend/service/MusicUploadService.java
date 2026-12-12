package com.watchparty.backend.service;

import com.watchparty.backend.config.MusicProperties;
import com.watchparty.backend.entity.AudioFile;
import com.watchparty.backend.model.AudioFileFormat;
import com.watchparty.backend.model.MusicState;
import com.watchparty.backend.model.MusicTrack;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.TrackProvider;
import com.watchparty.backend.model.TrackSource;
import com.watchparty.backend.repository.AudioFileRepository;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.storage.MediaStorage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Songs uploaded to a music room, in chunks (the protocol is {@link ChunkedUploadService}'s; this is
 * what becomes of the file). Once the last chunk arrived, the file is checked again (its type from
 * its first bytes, its exact size), its SHA-256 is worked out by streaming it from disk, it is moved
 * into the media storage as it is (never converted: it plays at its original quality), its
 * description is saved in PostgreSQL ({@link AudioFile}), and it joins the room's queue.
 * <p>
 * Files are served back byte for byte, with range requests, at {@code /api/rooms/{code}/music/file/{id}}
 * (public, like uploaded videos: an {@code <audio>} element cannot send a token, so the unguessable
 * id, told only to the room, is the key). They are deleted with their room.
 */
@Service
public class MusicUploadService implements UploadTarget {

    private static final Logger log = LoggerFactory.getLogger(MusicUploadService.class);

    static final String UNSUPPORTED_FILE =
            "Unsupported file. Upload an MP3, M4A, AAC, WAV, FLAC, OGG or Opus audio file";
    static final String FILE_PATH = "/music/file/";
    private static final int MAX_FILENAME_LENGTH = 255;
    private static final int HASH_BUFFER_BYTES = 64 * 1024;

    private final MusicService musicService;
    private final MediaStorage mediaStorage;
    private final AudioFileRepository audioFiles;
    private final MusicProperties properties;

    public MusicUploadService(MusicService musicService, MediaStorage mediaStorage, AudioFileRepository audioFiles,
                              MusicProperties properties) {
        this.musicService = musicService;
        this.mediaStorage = mediaStorage;
        this.audioFiles = audioFiles;
        this.properties = properties;
    }

    /** An uploaded song ready to be served, as the kind of file it is. */
    public record StoredSong(Resource resource, String contentType) {
    }

    @Override
    public UploadKind kind() {
        return UploadKind.SONG;
    }

    @Override
    public String authorize(UserPrincipal user, String rawCode) {
        return musicService.authorizeAdding(user, rawCode);
    }

    @Override
    public long maxFileBytes() {
        return properties.maxUploadBytes();
    }

    @Override
    public boolean hasKnownExtension(String filename) {
        return AudioFileFormat.hasKnownExtension(filename);
    }

    @Override
    public boolean looksRight(String filename, byte[] header) {
        return AudioFileFormat.detect(filename, header).isPresent();
    }

    @Override
    public String unsupportedMessage() {
        return UNSUPPORTED_FILE;
    }

    @Override
    public boolean sameFileIsSameUpload() {
        return true;
    }

    @Override
    public Completion complete(UserPrincipal user, UploadSession session) throws IOException {
        String code = session.roomCode();
        Path part = session.partFile();
        AudioFileFormat format = AudioFileFormat.detect(session.filename(), ChunkedUploadService.readHeader(part))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, UNSUPPORTED_FILE));
        long size = Files.size(part);
        if (size != session.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The file did not arrive whole. Try again.");
        }
        String sha256 = sha256Hex(part);
        // Again now: other uploads to the room may have finished while this one arrived
        checkRoom(code, size);

        UUID id = UUID.randomUUID(); // unguessable: it is the key to the file's URL
        mediaStorage.store(code, id, format, part);
        session.partFileStored();

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        UploadTarget.Details details = session.details();
        String title = TrackMetadataService.clean(details.title());
        String artist = TrackMetadataService.clean(details.artist());
        String album = TrackMetadataService.clean(details.album());
        MusicTrack track = new MusicTrack(id, title, artist, album, null, details.durationMs(),
                new TrackSource(TrackProvider.UPLOAD, "/api/rooms/" + code + FILE_PATH + id, null),
                user.id(), user.displayName(), now);
        AudioFile record = null;
        try {
            record = audioFiles.save(new AudioFile(id, code, cleanFilename(session.filename()),
                    code + "/" + id + "." + format.extension(), size, format.contentType(), sha256,
                    details.durationMs(), title, artist, album, user.id(), user.displayName(), now));
            MusicState state = musicService.appendTrack(code, user, track);
            log.info("Song {} uploaded to room {}: {} bytes, {}, sha-256 {}", id, code, size, format, sha256);
            return new Completion(null, state);
        } catch (RuntimeException e) {
            // It could not be recorded or join the queue (the database, the room closed, the queue
            // is full): it must not stay behind. The first failure is the one passed on
            mediaStorage.delete(code, id, format);
            if (record != null) {
                try {
                    record.markDeleted(Instant.now());
                    audioFiles.save(record);
                } catch (RuntimeException second) {
                    e.addSuppressed(second);
                }
            }
            throw e;
        }
    }

    /**
     * Before an upload starts, and again before it is kept: the queue has room for another song, and
     * the room's uploaded songs together stay within {@code app.music.max-room-bytes}, so one room
     * cannot fill the disk every room shares.
     */
    @Override
    public void checkRoom(String code, long size) {
        musicService.ensureQueueHasRoom(code);
        long stored = mediaStorage.bytesStored(code);
        if (stored + size > properties.maxRoomBytes()) {
            long left = Math.max(properties.maxRoomBytes() - stored, 0);
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "That song does not fit: the songs "
                    + "uploaded to a room can take up " + ChunkedUploadService.describeSize(properties.maxRoomBytes())
                    + " in all, and " + ChunkedUploadService.describeSize(left)
                    + " is left. Remove an uploaded song to make room.");
        }
    }

    /**
     * An uploaded song left its room's queue: nobody can choose it again, so its file is deleted and
     * its record marked deleted, as when its room closes. Whoever is still streaming it gets what is
     * already on its way. A failure is logged, never passed on: the song is gone from the queue
     * either way, and the room's cleanup deletes the file when the room closes.
     */
    @EventListener
    public void songRemoved(SongRemovedEvent event) {
        TrackSource source = event.track().source();
        if (source == null || source.provider() != TrackProvider.UPLOAD || source.url() == null) {
            return;
        }
        int at = source.url().lastIndexOf(FILE_PATH);
        UUID id;
        try {
            id = UUID.fromString(source.url().substring(at + FILE_PATH.length()));
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            log.warn("Removed song {} has no upload id in {}", event.track().id(), source.url());
            return;
        }
        try {
            audioFiles.findByIdAndRoomCodeAndDeletedAtIsNull(id, event.roomCode()).ifPresent(record -> {
                AudioFileFormat.fromExtension(record.storedExtension())
                        .ifPresent(format -> mediaStorage.delete(event.roomCode(), id, format));
                record.markDeleted(Instant.now());
                audioFiles.save(record);
                log.info("Song {} removed from room {}: its file was deleted", id, event.roomCode());
            });
        } catch (RuntimeException e) {
            log.warn("Could not delete the file of removed song {} in room {}", id, event.roomCode(), e);
        }
    }

    /**
     * An uploaded song of this room, for streaming. Empty when there is none (any more). Found on
     * disk alone: its file is there exactly while the song is (it is deleted when the song is
     * removed or the room closes), so this public address, asked again for every range of a song,
     * never waits on the database.
     */
    public Optional<StoredSong> find(String rawCode, UUID id) {
        return RoomCode.normalize(rawCode).flatMap(code -> Arrays.stream(AudioFileFormat.values())
                .flatMap(format -> mediaStorage.findFile(code, id, format)
                        .map(resource -> new StoredSong(resource, format.contentType())).stream())
                .findFirst());
    }

    /** SHA-256 of a file, read from disk in pieces (never all in memory). */
    static String sha256Hex(Path file) throws IOException {
        MessageDigest sha256 = ChunkedUploadService.newSha256();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[HASH_BUFFER_BYTES];
            int read;
            while ((read = in.read(buffer)) > 0) {
                sha256.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(sha256.digest());
    }

    // "C:\Music\My Song.flac" -> "My Song.flac": a name to show, never a path
    static String cleanFilename(String filename) {
        String name = filename.substring(Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1)
                .replaceAll("\\p{Cntrl}", "").trim();
        if (name.length() <= MAX_FILENAME_LENGTH) {
            return name.isEmpty() ? "audio" : name;
        }
        int dot = name.lastIndexOf('.');
        String extension = dot > 0 ? name.substring(dot) : "";
        return name.substring(0, MAX_FILENAME_LENGTH - extension.length()) + extension;
    }
}
