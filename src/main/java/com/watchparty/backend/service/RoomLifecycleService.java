package com.watchparty.backend.service;

import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.dto.RoomEvent;
import com.watchparty.backend.dto.RoomEvent.CloseReason;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.repository.RoomRepository.AwayParticipant;
import com.watchparty.backend.storage.VideoStorage;
import com.watchparty.backend.websocket.RoomConnection;
import com.watchparty.backend.websocket.RoomEventPublisher;
import com.watchparty.backend.websocket.WebSocketSessionRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.CloseStatus;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Host-controlled room lifecycle:
 * <ol>
 *   <li>A room stays open while its host has at least one WebSocket connection.</li>
 *   <li>When the host's last connection drops, a grace period starts (default 30s) and members get HOST_OFFLINE.</li>
 *   <li>If the host reconnects in time, the pending close is cancelled and members get HOST_ONLINE.</li>
 *   <li>Otherwise the room is deleted with its chat, playback state and uploaded videos, members get
 *       ROOM_CLOSED and every socket in the room is closed.</li>
 * </ol>
 * A newly created room gets the same grace period for its host's first connection.
 * <p>
 * Everyone else's presence is tracked the same way, with a consequence of its own size:
 * <ol>
 *   <li>The room is told when someone's first connection opens (PARTICIPANT_ONLINE) and when their last
 *       one closes (PARTICIPANT_OFFLINE).</li>
 *   <li>Someone who stays offline longer than the participant grace period (default 2 minutes), or who
 *       joined and never connected, is removed from the room: their place becomes free and the room
 *       gets PARTICIPANT_LEFT. They can join again like anyone else.</li>
 * </ol>
 * Pending closes and removals live in Redis, so they survive restarts. Connections do not: they
 * belong to the server process, so on startup the records of the previous process are discarded and
 * everyone gets the grace period to connect again (see {@link #forgetConnectionsOfPreviousProcess}).
 */
@Service
public class RoomLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(RoomLifecycleService.class);

    private static final CloseStatus ROOM_CLOSED_STATUS = new CloseStatus(4000, "Room closed");
    private static final CloseStatus LEFT_ROOM_STATUS = new CloseStatus(4001, "Left room");
    // Lets ROOM_CLOSED reach clients before their sockets are closed
    private static final Duration ROOM_CLOSED_SOCKET_DELAY = Duration.ofSeconds(1);
    private static final int CLOSE_BATCH_SIZE = 100;
    private static final int REMOVE_BATCH_SIZE = 100;

    private final RoomRepository roomRepository;
    private final RoomEventPublisher events;
    private final WebSocketSessionRegistry sockets;
    private final VideoStorage videoStorage;
    private final RoomProperties properties;

    /** Open STOMP sessions on this instance, by session id. */
    private final Map<String, RoomConnection> connections = new ConcurrentHashMap<>();

    public RoomLifecycleService(RoomRepository roomRepository, RoomEventPublisher events,
                                WebSocketSessionRegistry sockets, VideoStorage videoStorage,
                                RoomProperties properties) {
        this.roomRepository = roomRepository;
        this.events = events;
        this.sockets = sockets;
        this.videoStorage = videoStorage;
        this.properties = properties;
    }

    /**
     * Connections recorded in Redis belong to a server process. After a restart none of them exist
     * any more, but their records would keep hosts and participants "online" forever (and their rooms
     * open). Discard them and give everyone the usual grace period to connect again.
     * <p>
     * This assumes one server process per Redis database, which is all the in-memory message broker
     * supports anyway.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void forgetConnectionsOfPreviousProcess() {
        Instant now = Instant.now();
        Set<String> codes = roomRepository.findRoomsWithConnections();
        for (String code : codes) {
            roomRepository.resetConnections(code,
                    now.plus(properties.hostGracePeriod()), now.plus(properties.participantGracePeriod()));
        }
        if (!codes.isEmpty()) {
            log.info("Discarded the connection records of {} room(s) left by a previous run", codes.size());
        }
    }

    public void connected(String sessionId, RoomConnection connection) {
        connections.put(sessionId, connection);
        String code = connection.roomCode();

        if (roomRepository.participantConnected(code, sessionId, connection.userId(), properties.ttl())) {
            events.publish(RoomEvent.participantOnline(code, connection.userId()));
        }
        if (connection.host() && roomRepository.hostConnected(code, sessionId, properties.ttl())) {
            events.publish(RoomEvent.hostOnline(code));
        }
    }

    public void disconnected(String sessionId) {
        RoomConnection connection = connections.remove(sessionId); // disconnect events can be delivered twice
        if (connection == null) {
            return;
        }
        String code = connection.roomCode();
        // Whole milliseconds, which is what Redis keeps: the deadline in the event and the one in
        // the room's details are then the same instant
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        // The host is never removed for being away: their room closes instead
        Instant removeAt = connection.host() ? null : now.plus(properties.participantGracePeriod());
        if (roomRepository.participantDisconnected(code, sessionId, connection.userId(), removeAt)) {
            events.publish(RoomEvent.participantOffline(code, connection.userId()));
        }

        if (connection.host()) {
            Instant closeAt = now.plus(properties.hostGracePeriod());
            if (roomRepository.hostDisconnected(code, sessionId, closeAt)) {
                events.publish(RoomEvent.hostOffline(code, closeAt));
            }
        }
    }

    /** Closes a room right away (the host left). */
    public void closeRoom(String code, CloseReason reason) {
        if (roomRepository.delete(code)) {
            onRoomClosed(code, reason);
        }
    }

    /** Drops the sockets of someone who left the room. */
    public void disconnectParticipant(String code, UUID userId) {
        sockets.closeLater(sessionIds(c -> c.roomCode().equals(code) && c.userId().equals(userId)),
                LEFT_ROOM_STATUS, Duration.ZERO);
    }

    /** Closes rooms whose host did not (re)connect within the grace period. */
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.SECONDS)
    public void closeRoomsWithoutHost() {
        Instant now = Instant.now();
        for (String code : roomRepository.findRoomsDueForClosing(now, CLOSE_BATCH_SIZE)) {
            if (roomRepository.closeIfDue(code, now)) {
                log.info("Closed room {}: host did not reconnect within {}", code, properties.hostGracePeriod());
                onRoomClosed(code, CloseReason.HOST_TIMEOUT);
            }
        }
    }

    /** Removes participants who did not (re)connect within their grace period, freeing their places. */
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.SECONDS)
    public void removeParticipantsWhoStayedAway() {
        Instant now = Instant.now();
        for (AwayParticipant away : roomRepository.findParticipantsDueForRemoval(now, REMOVE_BATCH_SIZE)) {
            if (roomRepository.removeIfAway(away, now)) {
                log.info("Removed a participant from room {}: not connected for {}",
                        away.roomCode(), properties.participantGracePeriod());
                events.publish(RoomEvent.participantLeft(away.roomCode(), away.participantId()));
            }
        }
    }

    /** Keeps rooms alive in Redis for as long as their host is connected to this instance. */
    @Scheduled(fixedRate = 10, timeUnit = TimeUnit.MINUTES)
    public void keepHostedRoomsAlive() {
        connections.values().stream()
                .filter(RoomConnection::host)
                .map(RoomConnection::roomCode)
                .distinct()
                .forEach(code -> roomRepository.refreshTtl(code, properties.ttl()));
    }

    /**
     * Removes uploaded videos whose room no longer exists: rooms that expired without being closed,
     * leftovers from a restart, and files that could not be deleted while they were still being streamed.
     */
    @Scheduled(initialDelay = 10, fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    public void removeVideosOfClosedRooms() {
        for (String code : videoStorage.roomsWithVideos()) {
            if (!roomRepository.exists(code)) {
                videoStorage.deleteRoom(code);
            }
        }
    }

    private void onRoomClosed(String code, CloseReason reason) {
        events.publish(RoomEvent.roomClosed(code, reason));
        sockets.closeLater(sessionIds(c -> c.roomCode().equals(code)), ROOM_CLOSED_STATUS, ROOM_CLOSED_SOCKET_DELAY);
        videoStorage.deleteRoom(code);
    }

    private List<String> sessionIds(Predicate<RoomConnection> filter) {
        return connections.entrySet().stream()
                .filter(entry -> filter.test(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();
    }
}
