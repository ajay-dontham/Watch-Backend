package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.PlaybackState;

import java.util.List;

/**
 * Status of a chunked upload, so a client can resume after a drop by sending only the missing
 * chunks, or learn that the upload already finished (when the answer to its last chunk was lost).
 *
 * @param complete true once the file was stored and became the room's video
 * @param playback the room's playback state at that moment; only when complete
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UploadStatusResponse(
        String uploadId,
        long size,
        long chunkSize,
        int chunkCount,
        int receivedChunks,
        long receivedBytes,
        List<Integer> receivedIndexes,
        boolean complete,
        PlaybackState playback
) {
}
