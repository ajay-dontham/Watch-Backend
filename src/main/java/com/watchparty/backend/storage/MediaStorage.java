package com.watchparty.backend.storage;

import com.watchparty.backend.model.MediaFormat;
import com.watchparty.backend.model.VideoFileFormat;

import org.springframework.core.io.Resource;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Where uploaded files are kept: a video room's videos and a music room's songs. Files belong to a
 * room, are named by an unguessable id, and are stored exactly as uploaded (never converted).
 * {@link LocalMediaStorage} keeps them on this machine's disk; an object store (S3, Cloudflare R2
 * and the like) can replace it without touching the rest of the application: the key of a file is
 * its room, id and format.
 */
public interface MediaStorage {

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

    void store(String roomCode, UUID fileId, MediaFormat format, MultipartFile file) throws IOException;

    /** Moves a file that arrived in parts (see {@link #newPartFile}) into place, exactly as it was received. */
    void store(String roomCode, UUID fileId, MediaFormat format, Path partFile) throws IOException;

    /** A new, empty file for an upload that arrives in parts, which are written at their own positions. */
    Path newPartFile(String uploadId) throws IOException;

    /** Deletes a file made by {@link #newPartFile} (best effort: true if it is gone). */
    boolean deletePartFile(Path partFile);

    /** Deletes every part file. Only for startup, when no upload can be in progress. */
    void deleteAllPartFiles();

    /** A video of the room, whatever its format. */
    Optional<StoredVideo> find(String roomCode, UUID videoId);

    /** A file of the room stored in a known format (a song: its format is in its record). */
    Optional<Resource> findFile(String roomCode, UUID fileId, MediaFormat format);

    /** Deletes one video of the room (best effort). */
    void delete(String roomCode, UUID videoId);

    /** Deletes one file of the room stored in a known format (best effort). */
    void delete(String roomCode, UUID fileId, MediaFormat format);

    /**
     * Deletes every file of the room, videos and songs (best effort).
     *
     * @return whether the room had files stored
     */
    boolean deleteRoom(String roomCode);

    /** Codes of the rooms that currently have stored files. */
    Set<String> roomsWithFiles();

    /** How many bytes the room's stored files take up together. */
    long bytesStored(String roomCode);
}
