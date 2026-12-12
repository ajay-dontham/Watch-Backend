package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.MusicState;

import java.time.Instant;
import java.util.UUID;

/**
 * Pushed to everyone in a music room on {@code /topic/rooms/{code}/music}. A change to the queue
 * carries the complete state ({@code music}); a change to the playback alone (play, pause, seek, a
 * change of song) carries the playback without the queue ({@code playback}). Either way a client
 * that missed one message applies the next; {@code type} says what happened, for the people in the
 * room. People joining, leaving, going and coming back are the room's own events
 * ({@code PARTICIPANT_JOINED} and so on, on {@code /topic/rooms/{code}}), the same in video rooms
 * and music rooms.
 *
 * @param actorId   who made the change (MUSIC_BUFFERING: whose player it is)
 * @param music     the complete state after a change to the queue, and with MUSIC_STATE_SYNC
 * @param playback  the playback after a change to it alone (see {@link MusicPlayback})
 * @param buffering MUSIC_BUFFERING only: whether that player is waiting for data
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record MusicEvent(Type type, String roomCode, UUID actorId, Instant timestamp, MusicState music,
                         MusicPlayback playback, Boolean buffering) {

    public MusicEvent(Type type, String roomCode, UUID actorId, Instant timestamp, MusicState music) {
        this(type, roomCode, actorId, timestamp, music, null, null);
    }

    /** A change to the playback alone: the queue is not sent. */
    public static MusicEvent ofPlayback(Type type, String roomCode, UUID actorId, Instant timestamp,
                                        MusicState state) {
        return new MusicEvent(type, roomCode, actorId, timestamp, null, MusicPlayback.of(state), null);
    }

    public static MusicEvent buffering(String roomCode, UUID actorId, Instant timestamp, boolean buffering) {
        return new MusicEvent(Type.MUSIC_BUFFERING, roomCode, actorId, timestamp, null, null, buffering);
    }

    public enum Type {
        /** A song was added to, removed from or moved in the queue (the song playing stays). */
        MUSIC_QUEUE_UPDATED,
        /** The room is on another song: chosen, the one before ended, the one playing removed, or the first one added. */
        MUSIC_TRACK_CHANGED,
        MUSIC_PLAY,
        MUSIC_PAUSE,
        MUSIC_SEEK,
        /** The state as it is, for someone who just (re)connected: the answer to subscribing to {@code /app/rooms/{code}/music}. */
        MUSIC_STATE_SYNC,
        /** A listener's player started or stopped waiting for data. */
        MUSIC_BUFFERING
    }
}
