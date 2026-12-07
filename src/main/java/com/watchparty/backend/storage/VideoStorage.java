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

    /** True if there is room for an upload of this many bytes. */
    boolean hasSpaceFor(long bytes);

    void store(String roomCode, UUID videoId, VideoFileFormat format, MultipartFile file) throws IOException;

    /** Stores a file that was assembled from uploaded chunks, exactly as it was received. */
    void store(String roomCode, UUID videoId, VideoFileFormat format, Path source) throws IOException;

    Optional<StoredVideo> find(String roomCode, UUID videoId);

    /** Deletes every video of the room except one (best effort). */
    void deleteOthers(String roomCode, UUID videoIdToKeep);

    /** Deletes every video of the room (best effort). */
    void deleteRoom(String roomCode);

    /** Codes of the rooms that currently have stored videos. */
    Set<String> roomsWithVideos();
}
