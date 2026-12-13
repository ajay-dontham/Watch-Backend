package com.watchparty.backend.service;

import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.dto.RoomPreview;
import com.watchparty.backend.dto.RoomPreview.NowPlaying;
import com.watchparty.backend.exception.RoomNotFoundException;
import com.watchparty.backend.model.MusicState;
import com.watchparty.backend.model.MusicTrack;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.Room;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.RoomType;
import com.watchparty.backend.repository.RoomRepository;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;

/**
 * Which room a code opens, for the pages where someone enters a code before joining (signing in,
 * joining): "You're joining Sunday chill · Neon Tide is playing · 3 listening".
 * <p>
 * Asked without a token, by people who are not in the room, so it tells only what the room would
 * show anyone about to join it: its name and kind, its host's display name, how many people are in it
 * and how many fit, and what is on. Never who else is in it, anyone's id, or the address of an uploaded
 * file (its unguessable id is the only key to it). The caller limits how often an address may ask, and
 * counts codes that do not exist like joining does, so previews find rooms no faster than joining.
 */
@Service
public class RoomPreviewService {

    static final String NOT_A_CODE = "That is not a room code: a room code has 6 letters and digits.";

    private final RoomRepository roomRepository;
    private final PlaybackService playbackService;
    private final MusicService musicService;
    private final RoomProperties properties;

    public RoomPreviewService(RoomRepository roomRepository, PlaybackService playbackService,
                              MusicService musicService, RoomProperties properties) {
        this.roomRepository = roomRepository;
        this.playbackService = playbackService;
        this.musicService = musicService;
        this.properties = properties;
    }

    /**
     * The room with code {@code rawCode} (not case-sensitive). 400 when it cannot be a room code; 404
     * when there is no such room, or its host left long enough ago that it is closing.
     */
    public RoomPreview preview(String rawCode) {
        String code = RoomCode.normalize(rawCode)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, NOT_A_CODE));
        Room room = roomRepository.findByCode(code).orElseThrow(RoomNotFoundException::new);
        if (isClosing(code)) {
            throw new RoomNotFoundException();
        }
        NowPlaying nowPlaying = room.type() == RoomType.MUSIC
                ? nowPlaying(musicService.currentState(code))
                : nowPlaying(playbackService.currentState(code));
        return new RoomPreview(room.code(), room.name(), room.type(), room.hostName(),
                roomRepository.countParticipants(code), properties.maxParticipants(), nowPlaying);
    }

    /**
     * Its host is gone and their time to come back is over: the job that closes such rooms (every
     * second) is about to. A room whose host may still come back is shown, as it may still be joined.
     */
    private boolean isClosing(String code) {
        return roomRepository.findHostGraceDeadline(code)
                .map(deadline -> !deadline.isAfter(Instant.now()))
                .orElse(false);
    }

    /** The song the room is on, paused or not. Not its address, nor who added it. */
    private static NowPlaying nowPlaying(MusicState music) {
        MusicTrack song = music.queue().stream()
                .filter(track -> track.id().equals(music.currentTrackId()))
                .findFirst()
                .orElse(null);
        if (song == null || song.title() == null) {
            return null;
        }
        return new NowPlaying(song.title(), song.artist(), TrackMetadataService.artwork(song.artworkUrl()),
                song.source() == null ? null : song.source().provider());
    }

    /** The video's title, when whoever chose it gave one (an uploaded video has its file's name). */
    private static NowPlaying nowPlaying(PlaybackState playback) {
        if (playback.source() == null || playback.source().title() == null) {
            return null;
        }
        return new NowPlaying(playback.source().title(), null, null, null);
    }
}
