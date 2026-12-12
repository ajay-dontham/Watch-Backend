package com.watchparty.backend.service;

import com.watchparty.backend.model.MusicState;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.security.UserPrincipal;

import java.io.IOException;

/**
 * What a chunked upload is for, and what becomes of the file once it is whole: a video room's
 * video ({@link VideoUploadTarget}) or a music room's song ({@link MusicUploadService}). The
 * protocol, the checks of every chunk, disk space and resuming are the same for both and live in
 * {@link ChunkedUploadService}.
 */
interface UploadTarget {

    /**
     * What the person said about the file when the upload started: its title, and for songs what
     * their browser read from the file's tags and decoder (display only).
     */
    record Details(String title, String artist, String album, Long durationMs) {
    }

    /** What finishing the upload did to the room: its new video playback, or its new music. */
    record Completion(PlaybackState playback, MusicState music) {
    }

    UploadKind kind();

    /**
     * Whether this person may upload to this room right now. Checked when the upload starts and again
     * for every chunk. Returns the normalized room code.
     */
    String authorize(UserPrincipal user, String rawCode);

    /** The largest file accepted. */
    long maxFileBytes();

    /** Whether the name has an extension of a file this target accepts (its content is checked later). */
    boolean hasKnownExtension(String filename);

    /** Whether the first bytes are really a file of that kind: checked on the first chunk and when finishing. */
    boolean looksRight(String filename, byte[] header);

    /** What to tell someone whose file is not of a supported kind. */
    String unsupportedMessage();

    /**
     * Whether a file of {@code size} bytes may be added to the room now (room-wide limits, beyond the
     * size of one file and the free disk space): checked when the upload starts. Throws if not.
     */
    default void checkRoom(String roomCode, long size) {
    }

    /**
     * An identical upload by the same person to the same room, still in progress, is the same upload
     * (a repeated start, from another tab or a second click) rather than a second one.
     */
    boolean sameFileIsSameUpload();

    /**
     * The whole file is in the session's part file: check it, store it, and make it part of the room.
     * The part file is moved into storage (or left for the caller to delete when this throws).
     */
    Completion complete(UserPrincipal user, UploadSession session) throws IOException;
}
