package com.watchparty.backend.dto;

import com.watchparty.backend.model.PlaybackState;

/**
 * The answer to one chunk of a chunked upload: how much of the file has arrived, and the room's
 * playback state once the last chunk made the file whole.
 *
 * @param index          the chunk that was accepted, 0-based
 * @param uploadedChunks how many chunks have arrived so far
 * @param uploadedBytes how many bytes of the file have arrived so far
 * @param playback       the room's new playback state, present once the upload is complete
 */
public record UploadChunkResponse(
        int index,
        int uploadedChunks,
        long uploadedBytes,
        PlaybackState playback
) {
}
