package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.Participant;

import java.time.Instant;
import java.util.UUID;

/**
 * Pushed to every client subscribed to {@code /topic/rooms/{code}}. Only the fields relevant
 * to the event type are present.
 *
 * @param participant       PARTICIPANT_JOINED: who joined
 * @param participantId     PARTICIPANT_LEFT, PARTICIPANT_ONLINE, PARTICIPANT_OFFLINE: who it is about
 * @param hostGraceDeadline HOST_OFFLINE: the room closes at this time unless the host reconnects
 * @param reason            ROOM_CLOSED: why the room was closed
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RoomEvent(
        Type type,
        String roomCode,
        Instant timestamp,
        Participant participant,
        UUID participantId,
        Instant hostGraceDeadline,
        CloseReason reason
) {

    /**
     * PARTICIPANT_ONLINE / PARTICIPANT_OFFLINE are sent when someone's first connection opens or their
     * last one closes, for the host too. PARTICIPANT_LEFT is sent when someone leaves, and when someone
     * who stayed offline too long is removed.
     */
    public enum Type {
        PARTICIPANT_JOINED, PARTICIPANT_LEFT, PARTICIPANT_ONLINE, PARTICIPANT_OFFLINE,
        HOST_ONLINE, HOST_OFFLINE, ROOM_CLOSED
    }

    public enum CloseReason { HOST_LEFT, HOST_TIMEOUT }

    public static RoomEvent participantJoined(String roomCode, Participant participant) {
        return new RoomEvent(Type.PARTICIPANT_JOINED, roomCode, Instant.now(), participant, null, null, null);
    }

    public static RoomEvent participantLeft(String roomCode, UUID participantId) {
        return aboutParticipant(Type.PARTICIPANT_LEFT, roomCode, participantId);
    }

    public static RoomEvent participantOnline(String roomCode, UUID participantId) {
        return aboutParticipant(Type.PARTICIPANT_ONLINE, roomCode, participantId);
    }

    public static RoomEvent participantOffline(String roomCode, UUID participantId) {
        return aboutParticipant(Type.PARTICIPANT_OFFLINE, roomCode, participantId);
    }

    public static RoomEvent hostOnline(String roomCode) {
        return new RoomEvent(Type.HOST_ONLINE, roomCode, Instant.now(), null, null, null, null);
    }

    public static RoomEvent hostOffline(String roomCode, Instant graceDeadline) {
        return new RoomEvent(Type.HOST_OFFLINE, roomCode, Instant.now(), null, null, graceDeadline, null);
    }

    public static RoomEvent roomClosed(String roomCode, CloseReason reason) {
        return new RoomEvent(Type.ROOM_CLOSED, roomCode, Instant.now(), null, null, null, reason);
    }

    private static RoomEvent aboutParticipant(Type type, String roomCode, UUID participantId) {
        return new RoomEvent(type, roomCode, Instant.now(), null, participantId, null, null);
    }
}
