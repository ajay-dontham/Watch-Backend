package com.watchparty.backend.service;

import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.dto.RoomEvent;
import com.watchparty.backend.dto.RoomEvent.CloseReason;
import com.watchparty.backend.repository.AudioFileRepository;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.repository.RoomRepository.AwayParticipant;
import com.watchparty.backend.repository.RoomRepository.ConnectionRecords;
import com.watchparty.backend.repository.RoomRepository.Connected;
import com.watchparty.backend.storage.MediaStorage;
import com.watchparty.backend.websocket.RoomConnection;
import com.watchparty.backend.websocket.RoomEventPublisher;
import com.watchparty.backend.websocket.WebSocketSessionRegistry;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
 * While running, the records are compared with the connections really open now and then (see
 * {@link #reconcileConnectionRecords}), in case a Redis call failed when one opened or closed.
 */
@Service
public class RoomLifecycleService implements SmartInitializingSingleton {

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
    private final MediaStorage mediaStorage;
    private final RoomProperties properties;
    private final ChunkedUploadService uploads;
    private final AudioFileRepository audioFiles;

    /** Open STOMP sessions on this instance, by session id. */
    private final Map<String, RoomConnection> connections = new ConcurrentHashMap<>();

    public RoomLifecycleService(RoomRepository roomRepository, RoomEventPublisher events,
                                WebSocketSessionRegistry sockets, MediaStorage mediaStorage,
                                RoomProperties properties, ChunkedUploadService uploads,
                                AudioFileRepository audioFiles) {
        this.roomRepository = roomRepository;
        this.events = events;
        this.sockets = sockets;
        this.mediaStorage = mediaStorage;
        this.properties = properties;
        this.uploads = uploads;
        this.audioFiles = audioFiles;
    }

    /**
     * Runs once every bean exists: before the web server accepts its first connection and before
     * the scheduled jobs start, so a connection that opens right after startup is never forgotten.
     */
    @Override
    public void afterSingletonsInstantiated() {
        if (forgetConnectionsAtStartup) {
            forgetConnectionsOfPreviousProcess();
            songRecords.execute(this::markSongsOfGoneRooms);
        }
    }

    /**
     * The records of uploaded songs are marked deleted with their files, on a thread of their own:
     * the database is never waited for by the jobs that close rooms (every second), and it is not
     * asked anything when there is nothing to mark, so a database that sleeps when idle can sleep.
     */
    private final ExecutorService songRecords = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "song-records");
        thread.setDaemon(true);
        return thread;
    });
    /** Rooms whose song records are still to be marked deleted (retried if the database was away). */
    private final Set<String> songRecordsToMark = ConcurrentHashMap.newKeySet();

    @PreDestroy
    void stopMarkingSongRecords() {
        songRecords.shutdown();
    }

    private void markSongRecordsLater(String code) {
        songRecordsToMark.add(code);
        songRecords.execute(this::markPendingSongRecords);
    }

    private void markPendingSongRecords() {
        for (String code : songRecordsToMark) {
            try {
                audioFiles.markRoomDeleted(code, Instant.now());
                songRecordsToMark.remove(code);
            } catch (RuntimeException e) {
                log.warn("Could not mark the songs of room {} as deleted yet", code, e);
                return; // the database is away: the next cleanup tries again
            }
        }
    }

    /**
     * Once, at startup: songs recorded for rooms that are gone (their files went with a restart that
     * emptied the disk, or the database was away when they closed) are marked deleted.
     */
    private void markSongsOfGoneRooms() {
        try {
            for (String code : audioFiles.findRoomCodesWithLiveFiles()) {
                if (!roomRepository.exists(code)) {
                    audioFiles.markRoomDeleted(code, Instant.now());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Could not check the songs of closed rooms at startup", e);
        }
    }

    // Off only for the Docker image's training run (see the Dockerfile), which starts the
    // application without Redis to record the classes it loads
    @Value("${app.startup.forget-connections:true}")
    private boolean forgetConnectionsAtStartup;

    /**
     * Connections recorded in Redis belong to a server process. After a restart none of them exist
     * any more, but their records would keep hosts and participants "online" forever (and their rooms
     * open). Discard them and give everyone the usual grace period to connect again.
     * <p>
     * This assumes one server process per Redis database, which is all the in-memory message broker
     * supports anyway.
     */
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
        connections.put(sessionId, connection); // before Redis: see reconcileConnectionRecords
        String code = connection.roomCode();

        Connected result = roomRepository.participantConnected(code, sessionId, connection.userId(), properties.ttl());
        if (result == Connected.NOT_IN_ROOM) {
            // Removed (or the room closed) between the membership check of CONNECT and now: this
            // connection must not stay open, or a non-member could still chat and control playback
            connections.remove(sessionId);
            boolean roomOpen = roomRepository.exists(code);
            log.info("Closed a connection to room {}: {}", code, roomOpen ? "no longer a participant" : "room closed");
            sockets.closeLater(List.of(sessionId), roomOpen ? LEFT_ROOM_STATUS : ROOM_CLOSED_STATUS, Duration.ZERO);
            return;
        }
        if (result == Connected.CAME_ONLINE) {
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
        recordDisconnect(connection.roomCode(), sessionId, connection.userId(), connection.host());
    }

    private void recordDisconnect(String code, String sessionId, UUID userId, boolean host) {
        // Whole milliseconds, which is what Redis keeps: the deadline in the event and the one in
        // the room's details are then the same instant
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        // The host is never removed for being away: their room closes instead
        Instant removeAt = host ? null : now.plus(properties.participantGracePeriod());
        if (roomRepository.participantDisconnected(code, sessionId, userId, removeAt)) {
            events.publish(RoomEvent.participantOffline(code, userId));
        }

        if (host) {
            Instant closeAt = now.plus(properties.hostGracePeriod());
            if (roomRepository.hostDisconnected(code, sessionId, closeAt)) {
                events.publish(RoomEvent.hostOffline(code, closeAt));
            }
        }
    }

    /**
     * Connection records in Redis whose connection is not open on this server any more (a Redis call
     * failed when it closed) are handled as if it had just closed: otherwise the person would stay
     * "online" for ever, holding their place, and a host's room would never close. A connection is
     * added to {@code connections} before Redis records it and removed before Redis forgets it, so
     * a connection that is just opening is never mistaken for a stale one.
     */
    @Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    public void reconcileConnectionRecords() {
        for (String code : roomRepository.findRoomsWithConnections()) {
            ConnectionRecords records = roomRepository.findConnectionRecords(code);
            UUID hostId = roomRepository.findByCode(code).map(room -> room.hostId()).orElse(null);
            records.participantSessions().forEach((sessionId, userId) -> {
                if (!connections.containsKey(sessionId)) {
                    log.info("Forgot a stale connection record of room {}", code);
                    recordDisconnect(code, sessionId, userId, userId.equals(hostId));
                }
            });
            records.hostSessions().stream()
                    .filter(sessionId -> !connections.containsKey(sessionId)
                            && !records.participantSessions().containsKey(sessionId))
                    .forEach(sessionId -> {
                        log.info("Forgot a stale host connection record of room {}", code);
                        if (hostId != null) {
                            recordDisconnect(code, sessionId, hostId, true);
                        }
                    });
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
     * Removes uploaded files whose room no longer exists: rooms that expired without being closed,
     * leftovers from a restart, and files that could not be deleted while they were still being
     * streamed. The records of such rooms' songs are marked deleted (the database is only asked when
     * there is something to mark).
     */
    @Scheduled(initialDelay = 10, fixedDelay = 10, timeUnit = TimeUnit.MINUTES)
    public void removeVideosOfClosedRooms() {
        for (String code : mediaStorage.roomsWithFiles()) {
            if (!roomRepository.exists(code)) {
                mediaStorage.deleteRoom(code);
                songRecordsToMark.add(code);
            }
        }
        if (!songRecordsToMark.isEmpty()) {
            songRecords.execute(this::markPendingSongRecords);
        }
    }

    private void onRoomClosed(String code, CloseReason reason) {
        events.publish(RoomEvent.roomClosed(code, reason));
        sockets.closeLater(sessionIds(c -> c.roomCode().equals(code)), ROOM_CLOSED_STATUS, ROOM_CLOSED_SOCKET_DELAY);
        uploads.discardRoom(code);
        // Only a room that had uploaded files can have song records (most rooms have none)
        if (mediaStorage.deleteRoom(code)) {
            markSongRecordsLater(code);
        }
    }

    private List<String> sessionIds(Predicate<RoomConnection> filter) {
        return connections.entrySet().stream()
                .filter(entry -> filter.test(entry.getValue()))
                .map(Map.Entry::getKey)
                .toList();
    }
}
