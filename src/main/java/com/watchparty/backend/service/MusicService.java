package com.watchparty.backend.service;

import com.watchparty.backend.config.MusicProperties;
import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.dto.MusicEndedCommand;
import com.watchparty.backend.dto.MusicEvent;
import com.watchparty.backend.dto.MusicPlaybackCommand;
import com.watchparty.backend.dto.MusicTrackCommand;
import com.watchparty.backend.dto.TrackPreview;
import com.watchparty.backend.dto.YouTubeMatch;
import com.watchparty.backend.exception.RoomActionRefusedException;
import com.watchparty.backend.exception.RoomNotFoundException;
import com.watchparty.backend.model.MusicState;
import com.watchparty.backend.model.MusicTrack;
import com.watchparty.backend.model.Room;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.RoomType;
import com.watchparty.backend.model.TrackProvider;
import com.watchparty.backend.model.TrackSource;
import com.watchparty.backend.repository.MusicRepository;
import com.watchparty.backend.repository.MusicRepository.Stored;
import com.watchparty.backend.repository.MusicRepository.WriteResult;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.service.MusicLinkResolver.MusicLink;
import com.watchparty.backend.service.TrackMetadataService.Lookup;
import com.watchparty.backend.service.TrackMetadataService.Status;
import com.watchparty.backend.websocket.RoomConnection;
import com.watchparty.backend.websocket.RoomEventPublisher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * A music room's music: its queue, and its synchronized playback. Songs are added from links
 * (YouTube, YouTube Music, Spotify, audio files) or uploaded; play, pause, seek and changes of song
 * arrive over the room's WebSocket. Every change is stored with a compare-and-set and broadcast to
 * the room as the complete state (see {@link MusicEvent}), stamped with the server's clock and a new
 * version: the server is the single source of truth, and every listener's player follows it.
 * <p>
 * Like a video room's playback, a command carries the version of the state it was made from. One
 * made from an older state is refused when someone else changed the playback since, so a late play,
 * pause or seek cannot undo another person's newer action; and it carries the song it is about, so
 * it cannot touch the song the room moved on to.
 * <p>
 * The server never fetches music: it stores the reference, and each listener's browser plays it
 * from its source, through the provider's own player where there is one. The only network calls
 * are to the providers' official metadata endpoints (see {@link TrackMetadataService}) and, with a
 * YouTube key, to YouTube's search for a Spotify song (see {@link YouTubeMatchService}).
 */
@Service
public class MusicService {

    static final String VIDEO_ROOM = "This is a video room: it plays videos, not songs";
    static final String NOT_ALLOWED = "Only the host can add songs in this room";
    static final String NOT_ALLOWED_TO_CONTROL = "Only the host can control the music in this room";
    static final String NO_SONG = "Add a song first";
    static final String MOVED_ON = "The room moved on to another song.";
    static final String NOT_IN_QUEUE = "That song is no longer in the queue.";
    static final String CHANGED_AT_SAME_MOMENT = "Someone else changed the music at the same moment.";
    static final String NOT_ALLOWED_TO_REMOVE = "Only the host can remove songs that others added";
    static final String NOT_ALLOWED_TO_REMOVE_CURRENT =
            "Only the host can remove the song that is playing in this room";
    static final String NOT_ALLOWED_TO_REORDER = "Only the host can change the order of the queue";
    private static final String QUEUE_BUSY = "The queue is changing very quickly. Try again.";
    /** The same song from the same person within this long is a double click, not a wish to hear it twice. */
    static final Duration DUPLICATE_WINDOW = Duration.ofSeconds(10);
    /**
     * A player that says its song ended is believed when the room, by the server's clock, is at most
     * this far from that point: one that runs ahead of the room (a wrong clock) does not cut the
     * song short for the others.
     */
    static final long ENDED_TOLERANCE_MS = 3_000;
    private static final int MAX_WRITE_ATTEMPTS = 8;

    private final Logger log = LoggerFactory.getLogger(MusicService.class);

    private final RoomRepository roomRepository;
    private final MusicRepository musicRepository;
    private final TrackMetadataService metadata;
    private final YouTubeMatchService youTube;
    private final RoomEventPublisher events;
    private final RoomProperties roomProperties;
    private final MusicProperties properties;
    private final ApplicationEventPublisher songEvents;

    public MusicService(RoomRepository roomRepository, MusicRepository musicRepository, TrackMetadataService metadata,
                        YouTubeMatchService youTube, RoomEventPublisher events, RoomProperties roomProperties,
                        MusicProperties properties, ApplicationEventPublisher songEvents) {
        this.roomRepository = roomRepository;
        this.musicRepository = musicRepository;
        this.metadata = metadata;
        this.youTube = youTube;
        this.events = events;
        this.roomProperties = roomProperties;
        this.properties = properties;
        this.songEvents = songEvents;
    }

    /** The room's music right now, for its details. */
    public MusicState currentState(String code) {
        return musicRepository.find(code).state().withServerTime(System.currentTimeMillis());
    }

    /** The state as it is, for someone who just connected or reconnected (MUSIC_STATE_SYNC). */
    public MusicEvent stateSync(String code) {
        return new MusicEvent(MusicEvent.Type.MUSIC_STATE_SYNC, code, null, Instant.now(), currentState(code));
    }

    /**
     * Play, pause or seek in the current song, sent over the room's WebSocket. Refused when the
     * command is about a song the room has left, or was made from an older state than another
     * person's newer change (see the class comment). Broadcast as MUSIC_PLAY, MUSIC_PAUSE or
     * MUSIC_SEEK.
     */
    public void applyPlayback(RoomConnection connection, MusicPlaybackCommand command) {
        authorizeControl(connection);
        change(connection, command.version(), before -> {
            if (before.currentTrackId() == null) {
                throw new RoomActionRefusedException(NO_SONG);
            }
            if (!before.currentTrackId().equals(command.trackId())) {
                throw new RoomActionRefusedException(MOVED_ON);
            }
            MusicState after = before.withPlayback(command.playing(), command.positionMs(), connection.userId(),
                    System.currentTimeMillis());
            MusicEvent.Type type = before.playing() == after.playing() ? MusicEvent.Type.MUSIC_SEEK
                    : after.playing() ? MusicEvent.Type.MUSIC_PLAY : MusicEvent.Type.MUSIC_PAUSE;
            return new Change(after, type);
        });
    }

    /**
     * Puts the room on another song of its queue, from the beginning (next, previous, or one picked
     * from the queue). Choosing the current song again starts it over. Broadcast as
     * MUSIC_TRACK_CHANGED (MUSIC_SEEK when it starts the current song over).
     * <p>
     * A request for the song the room went to after the request was made changes nothing: a double
     * click on "next" sends "go to song B" twice, and two people may press "next" at the same moment;
     * the room is on song B already, which is what they all asked for.
     */
    public void changeTrack(RoomConnection connection, MusicTrackCommand command) {
        authorizeControl(connection);
        change(connection, command.version(), before -> {
            if (!before.hasTrack(command.trackId())) {
                throw new RoomActionRefusedException(NOT_IN_QUEUE);
            }
            boolean sameSong = command.trackId().equals(before.currentTrackId());
            if (sameSong && isOlder(command.version(), before)) {
                return null;
            }
            boolean playing = command.playing() != null ? command.playing() : before.playing();
            MusicState after = before.withCurrentTrack(command.trackId(), playing, connection.userId(),
                    System.currentTimeMillis());
            return new Change(after, sameSong ? MusicEvent.Type.MUSIC_SEEK : MusicEvent.Type.MUSIC_TRACK_CHANGED);
        });
    }

    /**
     * A listener's player reached the end of the song: the room goes on to the next song of the
     * queue, playing, or after the last one stays paused at the end. Only the first such report
     * changes anything; the room has moved on when the others arrive, and they are ignored without
     * an answer. Also ignored: a report for a song the room is not playing, or from a player that
     * ran ahead of the room (see {@link #ENDED_TOLERANCE_MS}).
     */
    public void trackEnded(RoomConnection connection, MusicEndedCommand command) {
        authorizeControl(connection);
        change(connection, null, before -> {
            if (!before.playing() || !command.trackId().equals(before.currentTrackId())) {
                return null;
            }
            long now = System.currentTimeMillis();
            long roomPositionMs = before.positionMs() + Math.round((now - before.updatedAt()) * before.playbackRate());
            if (roomPositionMs < command.positionMs() - ENDED_TOLERANCE_MS) {
                log.debug("Early end of song reported in room {} by {}: at {} ms, room at {} ms",
                        connection.roomCode(), connection.userId(), command.positionMs(), roomPositionMs);
                return null;
            }
            UUID next = nextTrackId(before);
            if (next == null) {
                return new Change(before.withPlayback(false, command.positionMs(), connection.userId(), now),
                        MusicEvent.Type.MUSIC_PAUSE);
            }
            return new Change(before.withCurrentTrack(next, true, connection.userId(), now),
                    MusicEvent.Type.MUSIC_TRACK_CHANGED);
        });
    }

    private static UUID nextTrackId(MusicState state) {
        List<MusicTrack> queue = state.queue();
        for (int i = 0; i < queue.size() - 1; i++) {
            if (queue.get(i).id().equals(state.currentTrackId())) {
                return queue.get(i + 1).id();
            }
        }
        return null;
    }

    /**
     * Tells the room that a listener's player is waiting for data, or is not any more. Shown to the
     * others only; nothing is stored. Anyone in the room may report their own player.
     */
    public void reportBuffering(RoomConnection connection, boolean buffering) {
        requireMusicRoom(connection);
        events.publishMusic(MusicEvent.buffering(connection.roomCode(), connection.userId(), Instant.now(), buffering));
    }

    /** A change to the playback, worked out from the state it applies to, and how to announce it. */
    private record Change(MusicState after, MusicEvent.Type type) {
    }

    /**
     * Applies a playback change with a compare-and-set, read again and worked out again if someone
     * else changed the music at the same moment (for example a song added to the queue). A change
     * made from an older playback version than the room is at is refused, unless every change since
     * was the same person's (their quick play-then-pause carries the version they last saw).
     *
     * @param version the playback version the command was made from; null: whatever the room is at
     * @param decide  the change for the state as it is now; null for none (nothing is broadcast)
     */
    private void change(RoomConnection connection, Long version, Function<MusicState, Change> decide) {
        String code = connection.roomCode();
        for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS; attempt++) {
            Stored stored = musicRepository.find(code);
            MusicState before = stored.state();
            Change change = decide.apply(before);
            if (change == null) {
                return;
            }
            if (isOlder(version, before) && !connection.userId().equals(before.updatedBy())) {
                log.debug("Stale music command for room {} from {}: version {}, room at {}",
                        code, connection.userId(), version, before.playbackVersion());
                throw new RoomActionRefusedException(CHANGED_AT_SAME_MOMENT);
            }
            WriteResult result = musicRepository.write(code, stored.revision(), change.after(), roomProperties.ttl());
            if (result == WriteResult.ROOM_GONE) {
                throw new RoomActionRefusedException("This room has closed.");
            }
            if (result == WriteResult.WRITTEN) {
                // The queue did not change: only the playback goes to the room
                events.publishMusic(MusicEvent.ofPlayback(change.type(), code, connection.userId(), Instant.now(),
                        change.after().withServerTime(System.currentTimeMillis())));
                return;
            }
        }
        throw new RoomActionRefusedException("The music is changing very quickly. Try again.");
    }

    private static boolean isOlder(Long version, MusicState state) {
        return version != null && version < state.playbackVersion();
    }

    private static void requireMusicRoom(RoomConnection connection) {
        if (connection.roomType() != RoomType.MUSIC) {
            throw new RoomActionRefusedException(VIDEO_ROOM);
        }
    }

    private static void authorizeControl(RoomConnection connection) {
        requireMusicRoom(connection);
        if (!connection.canControlPlayback()) {
            throw new AccessDeniedException(NOT_ALLOWED_TO_CONTROL);
        }
    }

    /**
     * What a pasted link is, without adding it: the song's details from its provider, and whether
     * it can be played here. Links this app does not recognise at all are a 400. A Spotify song also
     * comes with the same song on YouTube, when the server can look for it (see {@link #youTubeMatches}).
     */
    public TrackPreview preview(UserPrincipal user, String rawCode, String url) {
        authorizeAdding(user, rawCode);
        MusicLink link = resolve(url);
        if (!link.playable()) {
            return new TrackPreview(link.provider(), link.url(), false, link.unplayableReason(), null, null, null,
                    null);
        }
        Lookup lookup = metadata.lookup(link);
        String refusal = refusalFor(lookup);
        return new TrackPreview(link.provider(), link.url(), refusal == null, refusal,
                lookup.details().title(), lookup.details().artist(), lookup.details().artworkUrl(),
                youTubeMatches(link, lookup));
    }

    /**
     * YouTube videos of a Spotify song, which play in full for everyone (Spotify's player plays a
     * 30-second preview to listeners not signed in to Spotify); null for any other link. Only for a song Spotify
     * named: when Spotify could not be asked, its title is the stand-in "Spotify song", which is no
     * song to search for.
     */
    private List<YouTubeMatch> youTubeMatches(MusicLink link, Lookup lookup) {
        if (link.provider() != TrackProvider.SPOTIFY || lookup.status() != Status.FOUND) {
            return null;
        }
        return youTube.forSpotifySong(link.providerId(), lookup.details().title());
    }

    /**
     * Adds a song to the end of the queue. The first song of an empty room becomes its current song,
     * paused at the start. The link is resolved and checked again here: a client's preview is never
     * trusted.
     *
     * @return the room's new music state, also broadcast to the room
     */
    public MusicState addTrack(UserPrincipal user, String rawCode, String url) {
        String code = authorizeAdding(user, rawCode);
        MusicLink link = resolve(url);
        if (!link.playable()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, link.unplayableReason());
        }
        Lookup lookup = metadata.lookup(link);
        String refusal = refusalFor(lookup);
        if (refusal != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, refusal);
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        MusicTrack track = new MusicTrack(UUID.randomUUID(), lookup.details().title(), lookup.details().artist(),
                null, lookup.details().artworkUrl(), null,
                new TrackSource(link.provider(), link.url(), link.providerId()),
                user.id(), user.displayName(), now);
        return appendTrack(code, user, track);
    }

    /**
     * Adds a song to the end of the room's queue (stored with a compare-and-set, retried if someone
     * else changed the music at the same moment) and tells the room. The first song of an empty room
     * becomes its current song, paused at the start. The caller has authorized the person already.
     */
    MusicState appendTrack(String code, UserPrincipal user, MusicTrack track) {
        for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS; attempt++) {
            Stored stored = musicRepository.find(code);
            MusicState before = stored.state();
            if (before.queue().size() >= properties.maxQueueSize()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "The queue is full: it holds " + properties.maxQueueSize() + " songs");
            }
            if (justAdded(before.queue(), track)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "You just added that song");
            }
            MusicState after = before.withTrackAdded(track, user.id(), System.currentTimeMillis());
            WriteResult result = musicRepository.write(code, stored.revision(), after, roomProperties.ttl());
            if (result == WriteResult.ROOM_GONE) {
                throw new RoomNotFoundException();
            }
            if (result == WriteResult.WRITTEN) {
                MusicState state = after.withServerTime(System.currentTimeMillis());
                MusicEvent.Type type = before.currentTrackId() == null
                        ? MusicEvent.Type.MUSIC_TRACK_CHANGED
                        : MusicEvent.Type.MUSIC_QUEUE_UPDATED;
                events.publishMusic(new MusicEvent(type, code, user.id(), Instant.now(), state));
                return state;
            }
            // Someone else changed the music at the same moment: read it again and add to that
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "The queue is changing very quickly. Try again.");
    }

    /**
     * Removes a song from the queue (REST) and tells the room. Who may:
     * <ul>
     *   <li>the host: any song;</li>
     *   <li>anyone else: a song they added themselves;</li>
     *   <li>and the song that is playing only someone who may control the playback, since removing
     *       it moves the room on (see {@link MusicState#withTrackRemoved}).</li>
     * </ul>
     * A song that is not in the queue (any more) is a 404: removing it twice changes nothing.
     * An uploaded song's file is deleted with it.
     *
     * @return the room's new music state, also broadcast to the room
     */
    public MusicState removeTrack(UserPrincipal user, String rawCode, UUID trackId) {
        RoomAccess access = musicRoom(user, rawCode);
        String code = access.code();
        Room room = access.room();
        for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS; attempt++) {
            Stored stored = musicRepository.find(code);
            MusicState before = stored.state();
            int index = before.indexOf(trackId);
            if (index < 0) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, NOT_IN_QUEUE);
            }
            MusicTrack track = before.queue().get(index);
            if (!room.isHost(user.id()) && !user.id().equals(track.addedBy())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_ALLOWED_TO_REMOVE);
            }
            boolean playingNow = trackId.equals(before.currentTrackId());
            if (playingNow && !room.canControlPlayback(user.id())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_ALLOWED_TO_REMOVE_CURRENT);
            }
            MusicState after = before.withTrackRemoved(trackId, user.id(), System.currentTimeMillis());
            WriteResult result = musicRepository.write(code, stored.revision(), after, roomProperties.ttl());
            if (result == WriteResult.ROOM_GONE) {
                throw new RoomNotFoundException();
            }
            if (result == WriteResult.WRITTEN) {
                MusicState state = after.withServerTime(System.currentTimeMillis());
                MusicEvent.Type type = playingNow ? MusicEvent.Type.MUSIC_TRACK_CHANGED : MusicEvent.Type.MUSIC_QUEUE_UPDATED;
                events.publishMusic(new MusicEvent(type, code, user.id(), Instant.now(), state));
                songEvents.publishEvent(new SongRemovedEvent(code, track));
                return state;
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, QUEUE_BUSY);
    }

    /**
     * Moves a song of the queue to right after another one ({@code afterTrackId}), or to the top
     * (null). Only the host reorders the queue. Asking for where the song already is changes nothing
     * and tells nobody (a double click, or two windows of the same host).
     *
     * @return the room's music state, broadcast to the room when it changed
     */
    public MusicState moveTrack(UserPrincipal user, String rawCode, UUID trackId, UUID afterTrackId) {
        RoomAccess access = musicRoom(user, rawCode);
        String code = access.code();
        if (!access.room().isHost(user.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_ALLOWED_TO_REORDER);
        }
        if (trackId.equals(afterTrackId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A song cannot go after itself.");
        }
        for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS; attempt++) {
            Stored stored = musicRepository.find(code);
            MusicState before = stored.state();
            if (!before.hasTrack(trackId)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, NOT_IN_QUEUE);
            }
            if (afterTrackId != null && !before.hasTrack(afterTrackId)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "The queue changed: the song it was to follow is no longer in it.");
            }
            MusicState after = before.withTrackMoved(trackId, afterTrackId);
            if (after == before) {
                return before.withServerTime(System.currentTimeMillis());
            }
            WriteResult result = musicRepository.write(code, stored.revision(), after, roomProperties.ttl());
            if (result == WriteResult.ROOM_GONE) {
                throw new RoomNotFoundException();
            }
            if (result == WriteResult.WRITTEN) {
                MusicState state = after.withServerTime(System.currentTimeMillis());
                events.publishMusic(new MusicEvent(MusicEvent.Type.MUSIC_QUEUE_UPDATED, code, user.id(),
                        Instant.now(), state));
                return state;
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, QUEUE_BUSY);
    }

    /** Refuses (409) when the room's queue holds as many songs as it can: before an upload starts. */
    void ensureQueueHasRoom(String code) {
        if (musicRepository.find(code).state().queue().size() >= properties.maxQueueSize()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The queue is full: it holds " + properties.maxQueueSize() + " songs");
        }
    }

    /** A music room someone in it is asking about, and its normalized code. */
    record RoomAccess(String code, Room room) {
    }

    /** The caller must be in the room, and the room must be a music room. */
    private RoomAccess musicRoom(UserPrincipal user, String rawCode) {
        String code = RoomCode.normalize(rawCode).orElseThrow(RoomNotFoundException::new);
        Room room = roomRepository.findByCode(code).orElseThrow(RoomNotFoundException::new);
        if (!roomRepository.isParticipant(code, user.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Join the room first");
        }
        if (room.type() != RoomType.MUSIC) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, VIDEO_ROOM);
        }
        return new RoomAccess(code, room);
    }

    /**
     * The caller must be in the room, the room must be a music room, and the room must let them add
     * songs (the host always may; others when the room's {@code queueControl} is EVERYONE).
     * Returns the room code.
     */
    String authorizeAdding(UserPrincipal user, String rawCode) {
        RoomAccess access = musicRoom(user, rawCode);
        if (!access.room().canAddSongs(user.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, NOT_ALLOWED);
        }
        return access.code();
    }

    private static MusicLink resolve(String url) {
        try {
            return MusicLinkResolver.resolve(url);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** Why the provider's answer means the song cannot be played; null when it can. */
    private static String refusalFor(Lookup lookup) {
        return switch (lookup.status()) {
            case NOT_FOUND -> "That song does not exist, or it is private.";
            case NOT_EMBEDDABLE -> "The owner of that video does not allow it to be played on other sites.";
            default -> null;
        };
    }

    private static boolean justAdded(List<MusicTrack> queue, MusicTrack track) {
        if (queue.isEmpty()) {
            return false;
        }
        MusicTrack last = queue.get(queue.size() - 1);
        return Objects.equals(last.addedBy(), track.addedBy())
                && Objects.equals(last.source(), track.source())
                && Duration.between(last.addedAt(), track.addedAt()).compareTo(DUPLICATE_WINDOW) < 0;
    }
}
