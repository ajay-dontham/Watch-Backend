package com.watchparty.backend.service;

/**
 * Where lyrics come from. The app uses {@link LrclibLyricsProvider} (crowd-sourced, free, no key);
 * a licensed provider replaces it by implementing this interface.
 */
public interface LyricsProvider {

    /** The provider's name, shown to listeners with the lyrics it found. */
    String name();

    /** Never throws: a provider that cannot be reached answers {@link Status#UNAVAILABLE}. */
    Result find(Query query);

    /**
     * The song to look for.
     *
     * @param artist          null when not known (some links only give a title)
     * @param durationSeconds the recording's length, when known; null otherwise
     */
    record Query(String title, String artist, String album, Integer durationSeconds) {
    }

    enum Status {
        /** Lyrics found: timed ({@code syncedLrc}, in LRC format), plain, or both. */
        FOUND,
        /** The provider knows the song, and it has no words. */
        INSTRUMENTAL,
        NOT_FOUND,
        /** The provider could not be asked, or did not answer in time. */
        UNAVAILABLE
    }

    /**
     * @param syncedLrc lyrics with times, in LRC format ({@code [01:02.30] a line}); null if none
     * @param plain     the words without times; null if none
     * @param timedForThisRecording false when the times belong to another version of the song (a
     *                              different length), so they must not be followed
     * @param matchedArtist         the artist the song was taken to be by, when the song gave only its
     *                              title and the provider worked out whose it is; null otherwise
     */
    record Result(Status status, String syncedLrc, String plain, boolean timedForThisRecording,
                  String matchedArtist) {

        public Result(Status status, String syncedLrc, String plain, boolean timedForThisRecording) {
            this(status, syncedLrc, plain, timedForThisRecording, null);
        }

        public static Result of(Status status) {
            return new Result(status, null, null, false);
        }

        Result matchedTo(String artist) {
            return new Result(status, syncedLrc, plain, timedForThisRecording, artist);
        }
    }
}
