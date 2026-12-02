package com.watchparty.backend.model;

/** Who may choose the video and play, pause or seek in a room. The host always can. */
public enum PlaybackControl {
    EVERYONE,
    HOST_ONLY
}
