package com.watchparty.backend.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A music room's music: the queue and the song the room is on, with where it is. The server is
 * the single source of truth and every message carries the complete state, like a video room's
 * {@link PlaybackState}. Times are server epoch milliseconds.
 *
 * @param queue           the songs, in playing order
 * @param currentTrackId  the song the room is on; null while the queue is empty
 * @param playbackVersion goes up with every play, pause, seek or change of song
 * @param queueVersion    goes up with every change to the queue
 * @param serverTime      when this message was produced (absent in storage)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MusicState(
        List<MusicTrack> queue,
        UUID currentTrackId,
        boolean playing,
        long positionMs,
        double playbackRate,
        long updatedAt,
        UUID updatedBy,
        long playbackVersion,
        long queueVersion,
        Long serverTime
) {

    public MusicState {
        queue = queue == null ? List.of() : List.copyOf(queue);
    }

    /** A room before its first song. */
    public static MusicState empty() {
        return new MusicState(List.of(), null, false, 0, 1.0, 0, null, 0, 0, null);
    }

    /** The state as a message at server time {@code now}; null for storage, which keeps no message time. */
    public MusicState withServerTime(Long now) {
        return new MusicState(queue, currentTrackId, playing, positionMs, playbackRate, updatedAt, updatedBy,
                playbackVersion, queueVersion, now);
    }

    /** Playing or paused at {@code positionMs} of the current song, from {@code now}: a new playback version. */
    public MusicState withPlayback(boolean playing, long positionMs, UUID actorId, long now) {
        return new MusicState(queue, currentTrackId, playing, Math.max(positionMs, 0), playbackRate, now, actorId,
                playbackVersion + 1, queueVersion, null);
    }

    /** On another song of the queue, from its beginning: a new playback version. */
    public MusicState withCurrentTrack(UUID trackId, boolean playing, UUID actorId, long now) {
        return new MusicState(queue, trackId, playing, 0, playbackRate, now, actorId, playbackVersion + 1,
                queueVersion, null);
    }

    public boolean hasTrack(UUID trackId) {
        return indexOf(trackId) >= 0;
    }

    /** Where the song is in the queue; -1 if it is not there. */
    public int indexOf(UUID trackId) {
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i).id().equals(trackId)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The state without the song {@code trackId}, which must be in the queue. Removing the song the
     * room is on moves the room on, from the start: to the song that followed it, playing if the room
     * was; after the last song, back to the one before, paused; or, with nothing left, to no song.
     * That is a change of playback too (a new playback version).
     */
    public MusicState withTrackRemoved(UUID trackId, UUID actorId, long now) {
        int index = indexOf(trackId);
        List<MusicTrack> shorter = new ArrayList<>(queue);
        shorter.remove(index);
        if (!trackId.equals(currentTrackId)) {
            return new MusicState(shorter, currentTrackId, playing, positionMs, playbackRate, updatedAt, updatedBy,
                    playbackVersion, queueVersion + 1, null);
        }
        UUID next;
        boolean nextPlaying;
        if (index < shorter.size()) {
            next = shorter.get(index).id();
            nextPlaying = playing;
        } else if (!shorter.isEmpty()) {
            next = shorter.get(index - 1).id();
            nextPlaying = false;
        } else {
            next = null;
            nextPlaying = false;
        }
        return new MusicState(shorter, next, nextPlaying, 0, playbackRate, now, actorId, playbackVersion + 1,
                queueVersion + 1, null);
    }

    /**
     * The state with song {@code trackId} moved to right after {@code afterTrackId} (null: to the top).
     * Both must be in the queue. The same state when the song is there already. The room stays on
     * the song it is on, wherever that song now is.
     */
    public MusicState withTrackMoved(UUID trackId, UUID afterTrackId) {
        List<MusicTrack> reordered = new ArrayList<>(queue);
        MusicTrack moving = reordered.remove(indexOf(trackId));
        int at = 0;
        if (afterTrackId != null) {
            for (int i = 0; i < reordered.size(); i++) {
                if (reordered.get(i).id().equals(afterTrackId)) {
                    at = i + 1;
                }
            }
        }
        reordered.add(at, moving);
        if (reordered.equals(queue)) {
            return this;
        }
        return new MusicState(reordered, currentTrackId, playing, positionMs, playbackRate, updatedAt, updatedBy,
                playbackVersion, queueVersion + 1, null);
    }

    /**
     * The state with a song added at the end. The first song of an empty room becomes its current
     * song, paused at the start.
     */
    public MusicState withTrackAdded(MusicTrack track, UUID actorId, long now) {
        List<MusicTrack> longer = new ArrayList<>(queue);
        longer.add(track);
        if (currentTrackId != null) {
            return new MusicState(longer, currentTrackId, playing, positionMs, playbackRate, updatedAt, updatedBy,
                    playbackVersion, queueVersion + 1, null);
        }
        return new MusicState(longer, track.id(), false, 0, playbackRate, now, actorId,
                playbackVersion + 1, queueVersion + 1, null);
    }
}
