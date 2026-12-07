package com.watchparty.backend.storage;

import com.watchparty.backend.model.VideoFileFormat;

import org.springframework.core.io.Resource;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Where uploaded videos are kept. Files belong to a room and are stored exactly as uploaded.
 * {@link LocalVideoStorage} keeps them on this machine's disk; a cloud implementation
 * (S3 and the like) can replace it without touching the rest of the application.
 */
public interface VideoStorage {

    /** An uploaded video ready to be served. */
    record StoredVideo(Resource resource, VideoFileFormat format) {
    }

    /**
     * Disk space set aside for an upload while it arrives, so that uploads running at the same time
     * cannot together promise more space than there is. Closing it gives the space back; closing it
     * twice is harmless.
     */
    interface SpaceReservation extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Sets aside room for an upload of this many bytes, on top of the uploads already in progress.
     * Empty if the disk cannot take it.
     */
    Optional<SpaceReservation> reserve(long bytes);

    void store(String roomCode, UUID videoId, VideoFileFormat format, MultipartFile file) throws IOException;

    /** Moves a file that arrived in parts (see {@link #newPartFile}) into place, exactly as it was received. */
    void store(String roomCode, UUID videoId, VideoFileFormat format, Path partFile) throws IOException;

    /** A new, empty file for an upload that arrives in parts, which are written at their own positions. */
    Path newPartFile(String uploadId) throws IOException;

    /** Deletes a file made by {@link #newPartFile} (best effort: true if it is gone). */
    boolean deletePartFile(Path partFile);

    /** Deletes every part file. Only for startup, when no upload can be in progress. */
    void deleteAllPartFiles();

    Optional<StoredVideo> find(String roomCode, UUID videoId);

    /** Deletes one video of the room (best effort). */
    void delete(String roomCode, UUID videoId);

    /** Deletes every video of the room (best effort). */
    void deleteRoom(String roomCode);

    /** Codes of the rooms that currently have stored videos. */
    Set<String> roomsWithVideos();
}
