package com.watchparty.backend.dto;

/**
 * The answer to {@code POST /api/rooms/{code}/video/upload/init}: how the client should cut the file
 * into chunks, and where to send them.
 *
 * @param uploadId   the session the chunks belong to; finalizes and cleans itself up when complete
 * @param chunkSize  the size of every chunk but the last one
 * @param chunkCount how many chunks the file is cut into
 */
public record UploadInitResponse(
        String uploadId,
        long chunkSize,
        int chunkCount
) {
}
