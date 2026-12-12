package com.watchparty.backend.service;

import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.dto.CreateRoomRequest;
import com.watchparty.backend.dto.RoomEvent;
import com.watchparty.backend.dto.RoomEvent.CloseReason;
import com.watchparty.backend.dto.RoomResponse;
import com.watchparty.backend.exception.RoomNotFoundException;
import com.watchparty.backend.exception.RoomTypeMismatchException;
import com.watchparty.backend.model.MusicState;
import com.watchparty.backend.model.Participant;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.Room;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.RoomType;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.websocket.RoomEventPublisher;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;

@Service
public class RoomService {

    private static final int MAX_CODE_ATTEMPTS = 5;

    private final RoomRepository roomRepository;
    private final RoomLifecycleService lifecycleService;
    private final PlaybackService playbackService;
    private final MusicService musicService;
    private final RoomEventPublisher events;
    private final RoomProperties properties;

    public RoomService(RoomRepository roomRepository, RoomLifecycleService lifecycleService,
                       PlaybackService playbackService, MusicService musicService, RoomEventPublisher events,
                       RoomProperties properties) {
        this.roomRepository = roomRepository;
        this.lifecycleService = lifecycleService;
        this.playbackService = playbackService;
        this.musicService = musicService;
        this.events = events;
        this.properties = properties;
    }

    /**
     * Creates a room hosted by the caller (registered user or guest), who also becomes its first participant.
     * The host must then connect to the room's WebSocket within the grace period, or the room is closed.
     */
    public RoomResponse createRoom(UserPrincipal host, CreateRoomRequest request) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS); // what Redis keeps
        Instant hostConnectDeadline = now.plus(properties.hostGracePeriod());
        Participant hostParticipant = toParticipant(host, now);

        for (int attempt = 0; attempt < MAX_CODE_ATTEMPTS; attempt++) {
            Room room = new Room(RoomCode.generate(), request.name().trim(), host.id(), host.displayName(), now,
                    request.playbackControl(), request.type(), request.queueControl());

            if (roomRepository.create(room, hostParticipant, properties.ttl(), hostConnectDeadline)) {
                // Nobody is connected yet: the host has until the deadline to open the WebSocket
                boolean video = room.type() == RoomType.VIDEO;
                return RoomResponse.of(room, List.of(hostParticipant), Set.of(), hostConnectDeadline,
                        properties.maxParticipants(),
                        video ? PlaybackState.noVideo(now.toEpochMilli()) : null,
                        video ? null : MusicState.empty().withServerTime(now.toEpochMilli()),
                        now.toEpochMilli());
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Could not allocate a room code, please retry");
    }

    /**
     * Joins a room by code. Joining a room you are already in is a no-op.
     * Like a host, a new member must then connect to the room's WebSocket within a grace period, or
     * their place is given up again.
     *
     * @param expectedType the kind of room the caller means to enter, or null for whichever it is. A room
     *                     of the other kind is refused before anything changes: nobody takes a place
     *                     in a music room by opening it as a video room, or the reverse
     */
    public RoomResponse joinRoom(UserPrincipal user, String rawCode, RoomType expectedType) {
        String code = normalizeCode(rawCode);
        if (expectedType != null) {
            // A room's type never changes, so checking before joining cannot race with anything
            RoomType actual = roomRepository.findByCode(code).orElseThrow(RoomNotFoundException::new).type();
            if (actual != expectedType) {
                throw new RoomTypeMismatchException(actual);
            }
        }
        Instant now = Instant.now();
        Participant participant = toParticipant(user, now);

        switch (roomRepository.join(code, participant, properties.maxParticipants(), properties.ttl(),
                now.plus(properties.participantGracePeriod()))) {
            case ROOM_NOT_FOUND -> throw new RoomNotFoundException();
            case ROOM_FULL -> throw new ResponseStatusException(HttpStatus.CONFLICT, "Room is full");
            case JOINED -> events.publish(RoomEvent.participantJoined(code, participant));
            case ALREADY_MEMBER -> { /* nothing changed */ }
        }
        return loadRoom(code);
    }

    /** Room details, visible to its participants only. */
    public RoomResponse getRoom(UserPrincipal user, String rawCode) {
        RoomResponse room = loadRoom(normalizeCode(rawCode));

        boolean isMember = room.participants().stream().anyMatch(p -> p.id().equals(user.id()));
        if (!isMember) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Join the room to see its details");
        }
        return room;
    }

    /** Leaves a room. When the host leaves, the room is closed for everyone immediately. */
    public void leaveRoom(UserPrincipal user, String rawCode) {
        String code = normalizeCode(rawCode);
        Room room = roomRepository.findByCode(code).orElseThrow(RoomNotFoundException::new);

        if (room.hostId().equals(user.id())) {
            lifecycleService.closeRoom(code, CloseReason.HOST_LEFT);
        } else if (roomRepository.removeParticipant(code, user.id())) {
            events.publish(RoomEvent.participantLeft(code, user.id()));
            lifecycleService.disconnectParticipant(code, user.id());
        }
    }

    private RoomResponse loadRoom(String code) {
        Room room = roomRepository.findByCode(code).orElseThrow(RoomNotFoundException::new);
        return RoomResponse.of(room,
                roomRepository.findParticipants(code),
                roomRepository.findOnlineParticipants(code),
                roomRepository.findHostGraceDeadline(code).orElse(null),
                properties.maxParticipants(),
                room.type() == RoomType.VIDEO ? playbackService.currentState(code) : null,
                room.type() == RoomType.MUSIC ? musicService.currentState(code) : null,
                System.currentTimeMillis());
    }

    private static String normalizeCode(String rawCode) {
        return RoomCode.normalize(rawCode).orElseThrow(RoomNotFoundException::new);
    }

    private static Participant toParticipant(UserPrincipal user, Instant joinedAt) {
        return new Participant(user.id(), user.displayName(), user.guest(), joinedAt);
    }
}
