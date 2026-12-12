package com.watchparty.backend.model;

/**
 * Where a music room's song comes from. Only the first five can be played in a room; the others
 * are recognised so a pasted link can be answered with why it cannot be played, and are never
 * stored in a queue.
 */
public enum TrackProvider {
    /** A file a room member uploaded, served unchanged by this backend. */
    UPLOAD,
    /** An audio file on the web the browser plays itself (mp3, m4a, wav, flac, ogg...). */
    DIRECT_URL,
    /** A YouTube video, played in YouTube's IFrame Player (visible, under YouTube's rules). */
    YOUTUBE,
    /** A YouTube Music song: the same video id, played by the same YouTube player. */
    YOUTUBE_MUSIC,
    /** A Spotify track, played in Spotify's own embedded player (full songs only for listeners signed in to Spotify). */
    SPOTIFY,
    /** Recognised only: JioSaavn offers no way for other sites to play its songs. */
    JIOSAAVN,
    /** Recognised only: Apple's player needs a paid developer membership and a subscriber. */
    APPLE_MUSIC;

    /** Whether songs from here can be added to a queue and played. */
    public boolean playable() {
        return this != JIOSAAVN && this != APPLE_MUSIC;
    }
}
