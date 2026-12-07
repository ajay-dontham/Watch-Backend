package com.watchparty.backend.dto;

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
 */
public record UploadInitRequest(
        @NotBlank String filename,
        @Size(max = 200) String title,
        @PositiveOrZero long size
) {
}
