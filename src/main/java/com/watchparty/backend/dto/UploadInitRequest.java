package com.watchparty.backend.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * Starts a chunked upload: the client then sends the file in {@code chunkSize} pieces and the server
 * assembles them once the last one arrived.
 *
 * @param filename the file to upload, with its original extension (validated against it)
 * @param title    optional label, the backend's own name for the file when blank
 * @param size     the file's size in bytes, which the client already knows from the file it picked
 * @param artist   songs only, optional: what the browser read from the file's tags (display only)
 * @param album    songs only, optional, the same
 * @param durationMs songs only, optional: the length the browser's decoder found
 */
public record UploadInitRequest(
        @NotBlank String filename,
        @Size(max = 200) String title,
        @PositiveOrZero long size,
        @Size(max = 200) String artist,
        @Size(max = 200) String album,
        @PositiveOrZero @Max(MAX_DURATION_MS) Long durationMs
) {

    /** A song of more than a day is not a song. */
    public static final long MAX_DURATION_MS = 24L * 60 * 60 * 1000;

    /** A video upload's start: a file name, an optional title and the size. */
    public UploadInitRequest(String filename, String title, long size) {
        this(filename, title, size, null, null, null);
    }
}
