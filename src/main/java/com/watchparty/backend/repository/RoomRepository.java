package com.watchparty.backend.repository;

import com.watchparty.backend.model.Participant;
import com.watchparty.backend.model.Room;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Redis storage for rooms and their host-controlled lifecycle (key layout: see {@link RoomKeys}).
 * <p>
 * The per-room keys share a TTL that acts only as a safety net for abandoned data.
 * Every multi-step operation is a Lua script, so "check, then write" is atomic inside Redis
 * (e.g. a host reconnecting at the last moment can never race the room being deleted).
 * The lifecycle and presence scripts touch the global {@code rooms:closing} and {@code rooms:leaving}
 * indexes, so they need a standalone Redis (not Redis Cluster).
 * <p>
 * Two kinds of presence are kept. The host's connections decide whether the room stays open; everyone's
 * connections (the host's included) decide who is shown as online, and a participant who stays offline
 * too long is removed so their place becomes free.
 */
@Repository
public class RoomRepository {

    public enum JoinResult { JOINED, ALREADY_MEMBER, ROOM_NOT_FOUND, ROOM_FULL }

    /** Someone who has been away from a room for too long. */
    public record AwayParticipant(String roomCode, UUID participantId) {

        // "CODE:participantId", see RoomKeys.leavingMember
        static AwayParticipant parse(String member) {
            int separator = member.indexOf(':');
            return new AwayParticipant(member.substring(0, separator), UUID.fromString(member.substring(separator + 1)));
        }
    }

    // The lifecycle scripts all take KEYS: room, participants, hostSessions, closingIndex, playback, chat, sessions,
    // music

    // ARGV: roomJson, hostId, hostJson, ttlSeconds, code, hostConnectDeadlineMillis
    // Returns 1 if created, 0 if the code is already taken
    private static final RedisScript<Long> CREATE_ROOM = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[4])
            redis.call('DEL', KEYS[2], KEYS[3], KEYS[5], KEYS[6], KEYS[7], KEYS[8])
            redis.call('HSET', KEYS[2], ARGV[2], ARGV[3])
            redis.call('EXPIRE', KEYS[2], ARGV[4])
            -- the host must connect over WebSocket before this deadline, or the room is closed
            redis.call('ZADD', KEYS[4], ARGV[6], ARGV[5])
            return 1
            """, Long.class);

    // KEYS: room, participants, sessions, leavingIndex
    // ARGV: participantId, participantJson, maxParticipants, ttlSeconds, leavingMember, connectDeadlineMillis
    // Returns 1 joined, 0 already a member, -1 room not found, -2 room full
    private static final RedisScript<Long> JOIN_ROOM = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return -1
            end
            local alreadyMember = redis.call('HEXISTS', KEYS[2], ARGV[1]) == 1
            if not alreadyMember then
              if redis.call('HLEN', KEYS[2]) >= tonumber(ARGV[3]) then
                return -2
              end
              redis.call('HSET', KEYS[2], ARGV[1], ARGV[2])
              -- like the host of a new room, a new member must connect over WebSocket before this
              -- deadline, or their place is given up again
              redis.call('ZADD', KEYS[4], ARGV[6], ARGV[5])
            end
            redis.call('EXPIRE', KEYS[1], ARGV[4])
            redis.call('EXPIRE', KEYS[2], ARGV[4])
            if alreadyMember then
              return 0
            end
            return 1
            """, Long.class);

    // ARGV: sessionId, ttlSeconds, code
    // Registers a host connection and cancels any pending close.
    // Returns 1 if the host just came online (first open connection), 0 otherwise
    private static final RedisScript<Long> HOST_CONNECTED = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return 0
            end
            local wasOffline = redis.call('SCARD', KEYS[3]) == 0
            redis.call('SADD', KEYS[3], ARGV[1])
            redis.call('ZREM', KEYS[4], ARGV[3])
            for _, i in ipairs({1, 2, 3, 5, 6, 7, 8}) do
              redis.call('EXPIRE', KEYS[i], ARGV[2])
            end
            if wasOffline then
              return 1
            end
            return 0
            """, Long.class);

    // KEYS: room, hostSessions, closingIndex | ARGV: sessionId, closeAtMillis, code
    // Removes a host connection; if it was the last one, schedules the room to close.
    // Returns 1 if the grace period started, 0 otherwise
    private static final RedisScript<Long> HOST_DISCONNECTED = RedisScript.of("""
            if redis.call('SREM', KEYS[2], ARGV[1]) == 0 then
              return 0
            end
            if redis.call('EXISTS', KEYS[1]) == 0 or redis.call('SCARD', KEYS[2]) > 0 then
              return 0
            end
            redis.call('ZADD', KEYS[3], ARGV[2], ARGV[3])
            return 1
            """, Long.class);

    // ARGV: code, nowMillis
    // Deletes the room (with its playback state and chat) only if its close time has passed
    // and the host has not reconnected. Returns 1 if the room was closed, 0 otherwise
    private static final RedisScript<Long> CLOSE_IF_DUE = RedisScript.of("""
            local closeAt = redis.call('ZSCORE', KEYS[4], ARGV[1])
            if not closeAt or tonumber(closeAt) > tonumber(ARGV[2]) then
              return 0
            end
            redis.call('ZREM', KEYS[4], ARGV[1])
            if redis.call('SCARD', KEYS[3]) > 0 then
              return 0
            end
            local existed = redis.call('EXISTS', KEYS[1])
            redis.call('DEL', KEYS[1], KEYS[2], KEYS[3], KEYS[5], KEYS[6], KEYS[7], KEYS[8])
            return existed
            """, Long.class);

    // ARGV: code
    // Returns 1 if the room existed
    private static final RedisScript<Long> DELETE_ROOM = RedisScript.of("""
            local existed = redis.call('EXISTS', KEYS[1])
            redis.call('DEL', KEYS[1], KEYS[2], KEYS[3], KEYS[5], KEYS[6], KEYS[7], KEYS[8])
            redis.call('ZREM', KEYS[4], ARGV[1])
            return existed
            """, Long.class);

    // The presence scripts all take KEYS: room, participants, sessions, leavingIndex.
    // A participant is online while at least one of the room's open sessions is theirs.

    // ARGV: sessionId, participantId, leavingMember, ttlSeconds
    // Registers a connection and cancels the participant's pending removal.
    // Returns 1 if they just came online, 0 if they already were, -1 if they are not in the room (any more)
    private static final RedisScript<Long> PARTICIPANT_CONNECTED = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 or redis.call('HEXISTS', KEYS[2], ARGV[2]) == 0 then
              return -1
            end
            local wasOnline = false
            for _, owner in ipairs(redis.call('HVALS', KEYS[3])) do
              if owner == ARGV[2] then
                wasOnline = true
              end
            end
            redis.call('HSET', KEYS[3], ARGV[1], ARGV[2])
            redis.call('EXPIRE', KEYS[3], ARGV[4])
            redis.call('ZREM', KEYS[4], ARGV[3])
            if wasOnline then
              return 0
            end
            return 1
            """, Long.class);

    // ARGV: sessionId, participantId, leavingMember, removeAtMillis ('' for the host, who is never removed)
    // Removes a connection; if it was the participant's last one, schedules their removal.
    // Returns 1 if they just went offline, 0 otherwise
    private static final RedisScript<Long> PARTICIPANT_DISCONNECTED = RedisScript.of("""
            if redis.call('HDEL', KEYS[3], ARGV[1]) == 0 then
              return 0
            end
            if redis.call('EXISTS', KEYS[1]) == 0 or redis.call('HEXISTS', KEYS[2], ARGV[2]) == 0 then
              return 0
            end
            for _, owner in ipairs(redis.call('HVALS', KEYS[3])) do
              if owner == ARGV[2] then
                return 0
              end
            end
            if ARGV[4] ~= '' then
              redis.call('ZADD', KEYS[4], ARGV[4], ARGV[3])
            end
            return 1
            """, Long.class);

    // ARGV: participantId, leavingMember, nowMillis
    // Removes the participant only if their removal time has passed and they have not reconnected.
    // Returns 1 if they were removed, 0 otherwise
    private static final RedisScript<Long> REMOVE_IF_AWAY = RedisScript.of("""
            local removeAt = redis.call('ZSCORE', KEYS[4], ARGV[2])
            if not removeAt or tonumber(removeAt) > tonumber(ARGV[3]) then
              return 0
            end
            redis.call('ZREM', KEYS[4], ARGV[2])
            for _, owner in ipairs(redis.call('HVALS', KEYS[3])) do
              if owner == ARGV[1] then
                return 0
              end
            end
            return redis.call('HDEL', KEYS[2], ARGV[1])
            """, Long.class);

    // ARGV: participantId, leavingMember
    // Removes a participant who left, with their pending removal and session records.
    // Returns 1 if they were in the room
    private static final RedisScript<Long> REMOVE_PARTICIPANT = RedisScript.of("""
            redis.call('ZREM', KEYS[4], ARGV[2])
            local sessions = redis.call('HGETALL', KEYS[3])
            for i = 1, #sessions, 2 do
              if sessions[i + 1] == ARGV[1] then
                redis.call('HDEL', KEYS[3], sessions[i])
              end
            end
            return redis.call('HDEL', KEYS[2], ARGV[1])
            """, Long.class);

    // KEYS: room, participants, sessions, leavingIndex, hostSessions, closingIndex
    // ARGV: code, hostId, hostDeadlineMillis, participantDeadlineMillis
    // Forgets every connection of a room (they belonged to a server process that is gone) and gives
    // everyone the usual time to connect again. Returns 1 if the room exists
    private static final RedisScript<Long> RESET_CONNECTIONS = RedisScript.of("""
            redis.call('DEL', KEYS[3], KEYS[5])
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return 0
            end
            if not redis.call('ZSCORE', KEYS[6], ARGV[1]) then
              redis.call('ZADD', KEYS[6], ARGV[3], ARGV[1])
            end
            for _, id in ipairs(redis.call('HKEYS', KEYS[2])) do
              local member = ARGV[1] .. ':' .. id
              if id ~= ARGV[2] and not redis.call('ZSCORE', KEYS[4], member) then
                redis.call('ZADD', KEYS[4], ARGV[4], member)
              end
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;

    public RoomRepository(StringRedisTemplate redis, JsonMapper jsonMapper) {
        this.redis = redis;
        this.jsonMapper = jsonMapper;
    }

    // ---- Rooms and participants -------------------------------------------------------------

    /**
     * Stores a new room with its host as the first participant. Returns false if the code is taken.
     * The room closes at {@code hostConnectDeadline} unless the host connects over WebSocket first.
     */
    public boolean create(Room room, Participant host, Duration ttl, Instant hostConnectDeadline) {
        Long result = redis.execute(CREATE_ROOM, RoomKeys.lifecycle(room.code()),
                jsonMapper.writeValueAsString(room),
                host.id().toString(),
                jsonMapper.writeValueAsString(host),
                ttlSeconds(ttl),
                room.code(),
                String.valueOf(hostConnectDeadline.toEpochMilli()));
        return isOne(result);
    }

    /**
     * Adds a participant. Someone new is removed again at {@code connectDeadline} unless they connect
     * over WebSocket first; joining a room you are already in changes nothing.
     */
    public JoinResult join(String code, Participant participant, int maxParticipants, Duration ttl,
                           Instant connectDeadline) {
        Long result = redis.execute(JOIN_ROOM, RoomKeys.presence(code),
                participant.id().toString(),
                jsonMapper.writeValueAsString(participant),
                String.valueOf(maxParticipants),
                ttlSeconds(ttl),
                RoomKeys.leavingMember(code, participant.id()),
                String.valueOf(connectDeadline.toEpochMilli()));

        return switch (result == null ? -1 : result.intValue()) {
            case 1 -> JoinResult.JOINED;
            case 0 -> JoinResult.ALREADY_MEMBER;
            case -2 -> JoinResult.ROOM_FULL;
            default -> JoinResult.ROOM_NOT_FOUND;
        };
    }

    public boolean exists(String code) {
        return Boolean.TRUE.equals(redis.hasKey(RoomKeys.room(code)));
    }

    public Optional<Room> findByCode(String code) {
        return Optional.ofNullable(redis.opsForValue().get(RoomKeys.room(code)))
                .map(json -> jsonMapper.readValue(json, Room.class));
    }

    /** Participants in the order they joined. */
    public List<Participant> findParticipants(String code) {
        HashOperations<String, String, String> hash = redis.opsForHash();
        return hash.values(RoomKeys.participants(code)).stream()
                .map(json -> jsonMapper.readValue(json, Participant.class))
                .sorted(Comparator.comparing(Participant::joinedAt))
                .toList();
    }

    /** How many people are in the room, the host included, without reading who they are. */
    public int countParticipants(String code) {
        Long count = redis.opsForHash().size(RoomKeys.participants(code));
        return count == null ? 0 : count.intValue();
    }

    public boolean isParticipant(String code, UUID participantId) {
        return Boolean.TRUE.equals(redis.opsForHash().hasKey(RoomKeys.participants(code), participantId.toString()));
    }

    /** Removes someone who left. Returns true if they were in the room. */
    public boolean removeParticipant(String code, UUID participantId) {
        return isOne(redis.execute(REMOVE_PARTICIPANT, RoomKeys.presence(code),
                participantId.toString(), RoomKeys.leavingMember(code, participantId)));
    }

    /** Deletes the room and everything attached to it. Returns true if the room existed. */
    public boolean delete(String code) {
        return isOne(redis.execute(DELETE_ROOM, RoomKeys.lifecycle(code), code));
    }

    // ---- Host presence and lifecycle --------------------------------------------------------

    /** Records an open host connection and cancels any pending close. True if the host just came online. */
    public boolean hostConnected(String code, String sessionId, Duration ttl) {
        return isOne(redis.execute(HOST_CONNECTED, RoomKeys.lifecycle(code), sessionId, ttlSeconds(ttl), code));
    }

    /** Removes a host connection. True if it was the host's last one and the room will close at {@code closeAt}. */
    public boolean hostDisconnected(String code, String sessionId, Instant closeAt) {
        return isOne(redis.execute(HOST_DISCONNECTED,
                List.of(RoomKeys.room(code), RoomKeys.hostSessions(code), RoomKeys.CLOSING_INDEX),
                sessionId, String.valueOf(closeAt.toEpochMilli()), code));
    }

    /** Codes of rooms whose close time has passed (they may still be saved by a last-moment reconnect). */
    public Set<String> findRoomsDueForClosing(Instant now, int limit) {
        Set<String> codes = redis.opsForZSet().rangeByScore(RoomKeys.CLOSING_INDEX, 0, now.toEpochMilli(), 0, limit);
        return codes != null ? codes : Set.of();
    }

    /** Deletes the room if its close time has passed and the host is still offline. True if it was closed. */
    public boolean closeIfDue(String code, Instant now) {
        return isOne(redis.execute(CLOSE_IF_DUE, RoomKeys.lifecycle(code), code, String.valueOf(now.toEpochMilli())));
    }

    /** When the room closes unless its host (re)connects; empty while the host is connected. */
    public Optional<Instant> findHostGraceDeadline(String code) {
        Double closeAt = redis.opsForZSet().score(RoomKeys.CLOSING_INDEX, code);
        return Optional.ofNullable(closeAt).map(millis -> Instant.ofEpochMilli(millis.longValue()));
    }

    // ---- Presence of every participant ------------------------------------------------------

    /** Who has at least one open connection to the room. */
    public Set<UUID> findOnlineParticipants(String code) {
        HashOperations<String, String, String> hash = redis.opsForHash();
        return hash.values(RoomKeys.sessions(code)).stream().map(UUID::fromString).collect(Collectors.toSet());
    }

    /** What recording a new connection found. */
    public enum Connected {
        /** It is the participant's first open connection. */
        CAME_ONLINE,
        /** They already had another one. */
        ALREADY_ONLINE,
        /** The room is gone, or they are no longer in it (removed a moment before): nothing was recorded. */
        NOT_IN_ROOM
    }

    /** Records an open connection and cancels the participant's pending removal. */
    public Connected participantConnected(String code, String sessionId, UUID participantId, Duration ttl) {
        Long result = redis.execute(PARTICIPANT_CONNECTED, RoomKeys.presence(code),
                sessionId, participantId.toString(), RoomKeys.leavingMember(code, participantId), ttlSeconds(ttl));
        if (result == null || result < 0) {
            return Connected.NOT_IN_ROOM;
        }
        return result == 1 ? Connected.CAME_ONLINE : Connected.ALREADY_ONLINE;
    }

    /**
     * The connections recorded for a room: session id to participant id, and which sessions are the
     * host's. For comparing with the connections that are really open.
     */
    public record ConnectionRecords(Map<String, UUID> participantSessions, Set<String> hostSessions) {
    }

    public ConnectionRecords findConnectionRecords(String code) {
        HashOperations<String, String, String> hash = redis.opsForHash();
        Map<String, UUID> participantSessions = new HashMap<>();
        hash.entries(RoomKeys.sessions(code)).forEach((session, owner) -> participantSessions.put(session, UUID.fromString(owner)));
        Set<String> hostSessions = redis.opsForSet().members(RoomKeys.hostSessions(code));
        return new ConnectionRecords(participantSessions, hostSessions == null ? Set.of() : hostSessions);
    }

    /**
     * Removes a connection. True if it was the participant's last one. With a {@code removeAt}, they
     * are then removed from the room at that time unless they reconnect; the host, who is never
     * removed, passes none.
     */
    public boolean participantDisconnected(String code, String sessionId, UUID participantId, Instant removeAt) {
        return isOne(redis.execute(PARTICIPANT_DISCONNECTED, RoomKeys.presence(code),
                sessionId, participantId.toString(), RoomKeys.leavingMember(code, participantId),
                removeAt == null ? "" : String.valueOf(removeAt.toEpochMilli())));
    }

    /** Participants whose removal time has passed (a last-moment reconnect may still save them). */
    public List<AwayParticipant> findParticipantsDueForRemoval(Instant now, int limit) {
        Set<String> members = redis.opsForZSet().rangeByScore(RoomKeys.LEAVING_INDEX, 0, now.toEpochMilli(), 0, limit);
        if (members == null) {
            return List.of();
        }
        return members.stream().map(AwayParticipant::parse).toList();
    }

    /** Removes the participant if their removal time has passed and they are still offline. True if removed. */
    public boolean removeIfAway(AwayParticipant away, Instant now) {
        return isOne(redis.execute(REMOVE_IF_AWAY, RoomKeys.presence(away.roomCode()),
                away.participantId().toString(),
                RoomKeys.leavingMember(away.roomCode(), away.participantId()),
                String.valueOf(now.toEpochMilli())));
    }

    /** Codes of rooms that have connection records, whether or not those connections still exist. */
    public Set<String> findRoomsWithConnections() {
        Set<String> codes = new HashSet<>();
        for (String pattern : List.of(RoomKeys.sessions("*"), RoomKeys.hostSessions("*"))) {
            try (Cursor<String> keys = redis.scan(ScanOptions.scanOptions().match(pattern).count(500).build())) {
                // room:{CODE}:sessions -> CODE
                keys.forEachRemaining(key -> codes.add(key.substring(key.indexOf('{') + 1, key.indexOf('}'))));
            }
        }
        return codes;
    }

    /**
     * Forgets every recorded connection of a room and gives its host and participants until the
     * given times to connect again. For connections that belonged to a server process that is gone.
     */
    public void resetConnections(String code, Instant hostDeadline, Instant participantDeadline) {
        String hostId = findByCode(code).map(room -> room.hostId().toString()).orElse("");
        redis.execute(RESET_CONNECTIONS,
                List.of(RoomKeys.room(code), RoomKeys.participants(code), RoomKeys.sessions(code),
                        RoomKeys.LEAVING_INDEX, RoomKeys.hostSessions(code), RoomKeys.CLOSING_INDEX),
                code, hostId,
                String.valueOf(hostDeadline.toEpochMilli()),
                String.valueOf(participantDeadline.toEpochMilli()));
    }

    /** Extends the safety-net TTL of a room whose host is connected. */
    public void refreshTtl(String code, Duration ttl) {
        for (String key : RoomKeys.allOf(code)) {
            redis.expire(key, ttl);
        }
    }

    private static String ttlSeconds(Duration ttl) {
        return String.valueOf(Math.max(1, ttl.toSeconds()));
    }

    private static boolean isOne(Long result) {
        return result != null && result == 1L;
    }
}
