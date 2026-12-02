package com.watchparty.backend.model;

public enum VideoSourceType {
    /** A video file or stream the browser can play itself (mp4, webm, HLS...), at its original quality. */
    DIRECT_URL,
    /** Played through the YouTube IFrame Player API, under YouTube's own restrictions. */
    YOUTUBE,
    /** A file a room member uploaded, served unchanged by this backend for as long as the room is open. */
    UPLOAD
}
