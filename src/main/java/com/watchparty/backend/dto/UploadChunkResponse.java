package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.MusicState;

import com.watchparty.backend.model.PlaybackState;

/**
 * The answer to one chunk of a chunked upload: how much of the file has arrived, and, once the last
 * chunk made the file whole, what that did to the room: a video room's playback state, or a music
 * room's music.
 *
 * @param index          the chunk that was accepted, 0-based
 * @param uploadedChunks how many chunks have arrived so far
 * @param uploadedBytes how many bytes of the file have arrived so far
 * @param playback       the room's new playback state, present once a video upload is complete
 *                       ({@code null} until then, and for songs)
 * @param music          the room's new music, once a song upload is complete; absent otherwise
 */
public record UploadChunkResponse(
        int index,
        int uploadedChunks,
        long uploadedBytes,
        PlaybackState playback,
        @JsonInclude(JsonInclude.Include.NON_NULL) MusicState music
) {

    /** The answer while the upload is not complete yet. */
    public static UploadChunkResponse progress(int index, int uploadedChunks, long uploadedBytes) {
        return new UploadChunkResponse(index, uploadedChunks, uploadedBytes, null, null);
    }
}
