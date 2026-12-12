package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.MusicState;
import com.watchparty.backend.model.Participant;
import com.watchparty.backend.model.PlaybackControl;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.Room;
import com.watchparty.backend.model.RoomType;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A room as its participants see it, at the time of the response.
 *
 * @param participants      everyone in the room, in the order they joined, with whether each is connected
 * @param hostOnline        whether the host is connected. A room only stays open while they are
 * @param hostGraceDeadline while the host is not connected: when the room closes unless they (re)connect.
 *                          Absent while they are connected
 * @param type              VIDEO or MUSIC: which experience the room is
 * @param queueControl      MUSIC rooms: who may add songs (EVERYONE or HOST_ONLY; the host always may).
 *                          Absent in VIDEO rooms
 * @param playback          VIDEO rooms: the room's playback state, so a client that just joined can start
 *                          in sync straight away. Its {@code serverTime} is the server's clock at this
 *                          response. Absent in MUSIC rooms
 * @param music             MUSIC rooms: the queue and playback (see {@link MusicState}). Absent in VIDEO rooms
 * @param serverTime        the server's clock (epoch milliseconds) at this response, to measure
 *                          {@code hostGraceDeadline} against
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RoomResponse(
        String code,
        String name,
        RoomType type,
        UUID hostId,
        String hostName,
        Instant createdAt,
        PlaybackControl playbackControl,
        PlaybackControl queueControl,
        int maxParticipants,
        List<ParticipantResponse> participants,
        boolean hostOnline,
        Instant hostGraceDeadline,
        PlaybackState playback,
        MusicState music,
        long serverTime
) {

    /**
     * @param online whether this person has an open connection to the room right now. Someone who
     *               stays offline too long is removed from the room
     */
    public record ParticipantResponse(UUID id, String displayName, boolean guest, Instant joinedAt, boolean online) {
    }

    /**
     * @param online            ids of the participants who are connected
     * @param hostGraceDeadline when the room closes unless the host (re)connects; null while they are connected
     * @param playback          the video playback state; null for a music room
     * @param music             the music state; null for a video room
     */
    public static RoomResponse of(Room room, List<Participant> participants, Set<UUID> online,
                                  Instant hostGraceDeadline, int maxParticipants, PlaybackState playback,
                                  MusicState music, long serverTime) {
        return new RoomResponse(
                room.code(),
                room.name(),
                room.type(),
                room.hostId(),
                room.hostName(),
                room.createdAt(),
                room.playbackControl(),
                room.queueControl(),
                maxParticipants,
                participants.stream()
                        .map(p -> new ParticipantResponse(p.id(), p.displayName(), p.guest(), p.joinedAt(),
                                online.contains(p.id())))
                        .toList(),
                hostGraceDeadline == null,
                hostGraceDeadline,
                playback,
                music,
                serverTime
        );
    }
}
