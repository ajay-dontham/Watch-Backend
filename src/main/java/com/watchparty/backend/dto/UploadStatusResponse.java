package com.watchparty.backend.dto;

import java.util.List;

/**
 * Status of a chunked upload, so a client can resume after a drop by sending only missing chunks.
 */
public record UploadStatusResponse(
        String uploadId,
        long size,
        long chunkSize,
        int chunkCount,
        int receivedChunks,
        long receivedBytes,
        List<Integer> receivedIndexes
) {
}
