package com.watchparty.backend.model;

/**
 * What a room is for. Chosen when the room is created and never changed. Rooms share everything
 * else (participants, presence, chat, the WebSocket connection); each type has its own playback.
 */
public enum RoomType {
    /** Watch videos together: links, YouTube or uploaded files, see {@link VideoSource}. */
    VIDEO,
    /** Listen to music together. */
    MUSIC
}
