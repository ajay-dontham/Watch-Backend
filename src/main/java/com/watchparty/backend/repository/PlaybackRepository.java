package com.watchparty.backend.repository;

import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.VideoSource;
import com.watchparty.backend.model.VideoSourceType;

import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Redis storage for a room's selected video and playback state (a Hash, see {@link RoomKeys}).
 * Each change is one Lua script that bumps the version and returns the complete new state, so
 * concurrent commands are applied one after another and every change gets a unique, increasing version.
 */
@Repository
public class PlaybackRepository {

    private static final String TYPE = "type";
    private static final String URL = "url";
    private static final String VIDEO_ID = "videoId";
    private static final String TITLE = "title";
    private static final String PLAYING = "playing";
    private static final String POSITION_MS = "positionMs";
    private static final String RATE = "rate";
    private static final String UPDATED_AT = "updatedAt";
    private static final String UPDATED_BY = "updatedBy";
    private static final String VERSION = "version";

    // KEYS: room, playback | ARGV: type, url, videoId, title, nowMillis, actorId, ttlSeconds
    // Selects a video and resets playback to paused at the start. Returns the new state, or {} if the room is gone
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SET_VIDEO = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return {}
            end
            redis.call('HINCRBY', KEYS[2], 'version', 1)
            redis.call('HSET', KEYS[2],
                'type', ARGV[1], 'url', ARGV[2], 'videoId', ARGV[3], 'title', ARGV[4],
                'playing', '0', 'positionMs', '0', 'rate', '1',
                'updatedAt', ARGV[5], 'updatedBy', ARGV[6])
            redis.call('EXPIRE', KEYS[2], ARGV[7])
            return redis.call('HGETALL', KEYS[2])
            """, List.class);

    // Added to a script's answer: whether it changed the state ('1') or found the command stale ('0')
    private static final String APPLIED = "_applied";

    // KEYS: room, playback | ARGV: playing (1/0), positionMillis, rate ('' keeps the current one), nowMillis, actorId,
    //       expectedVersion ('' for a client that did not send one, which means: always apply)
    // Returns the state with '_applied', or {} if the room is gone or has no video yet.
    // A command made from an older version than the room is at is stale, unless every change since
    // was made by the same person (their quick play-then-pause, or a seek bar being dragged, carry
    // the version they last saw). A stale command is not applied, so a late one cannot override
    // what someone else did in the meantime; the current state comes back with '_applied' = '0'.
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> UPDATE_PLAYBACK = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 or redis.call('HEXISTS', KEYS[2], 'url') == 0 then
              return {}
            end
            local version = tonumber(redis.call('HGET', KEYS[2], 'version')) or 0
            if ARGV[6] ~= '' and tonumber(ARGV[6]) < version
                and redis.call('HGET', KEYS[2], 'updatedBy') ~= ARGV[5] then
              local current = redis.call('HGETALL', KEYS[2])
              table.insert(current, '_applied')
              table.insert(current, '0')
              return current
            end
            redis.call('HINCRBY', KEYS[2], 'version', 1)
            redis.call('HSET', KEYS[2],
                'playing', ARGV[1], 'positionMs', ARGV[2], 'updatedAt', ARGV[4], 'updatedBy', ARGV[5])
            if ARGV[3] ~= '' then
              redis.call('HSET', KEYS[2], 'rate', ARGV[3])
            end
            local updated = redis.call('HGETALL', KEYS[2])
            table.insert(updated, '_applied')
            table.insert(updated, '1')
            return updated
            """, List.class);

    private final StringRedisTemplate redis;

    public PlaybackRepository(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Selects the room's video. Empty if the room no longer exists. */
    public Optional<PlaybackState> setVideo(String code, VideoSource source, UUID actorId, long now, Duration ttl) {
        List<?> result = redis.execute(SET_VIDEO, keys(code),
                source.type().name(),
                source.url(),
                orEmpty(source.videoId()),
                orEmpty(source.title()),
                String.valueOf(now),
                actorId.toString(),
                String.valueOf(Math.max(1, ttl.toSeconds())));
        return toState(toMap(result), now);
    }

    /**
     * Applies a play/pause/seek. Empty if the room no longer exists or no video has been selected.
     * A stale command (see the script) is not applied: the answer then has {@code applied = false}
     * and the state the room is at.
     *
     * @param expectedVersion the version of the state the client acted from, or null to apply anyway
     */
    public Optional<PlaybackUpdate> update(String code, boolean playing, long positionMs, Double playbackRate,
                                           UUID actorId, long now, Long expectedVersion) {
        List<?> result = redis.execute(UPDATE_PLAYBACK, keys(code),
                playing ? "1" : "0",
                String.valueOf(positionMs),
                playbackRate == null ? "" : playbackRate.toString(),
                String.valueOf(now),
                actorId.toString(),
                expectedVersion == null ? "" : String.valueOf(expectedVersion));
        Map<String, String> hash = toMap(result);
        boolean applied = "1".equals(hash.remove(APPLIED));
        return toState(hash, now).map(state -> new PlaybackUpdate(state, applied));
    }

    /** The answer to a play/pause/seek: the room's state, and whether the command changed it. */
    public record PlaybackUpdate(PlaybackState state, boolean applied) {
    }

    /** The current state, stamped with {@code now} as its server time. Empty if no video has been selected. */
    public Optional<PlaybackState> find(String code, long now) {
        HashOperations<String, String, String> hash = redis.opsForHash();
        return toState(hash.entries(RoomKeys.playback(code)), now);
    }

    private static List<String> keys(String code) {
        return List.of(RoomKeys.room(code), RoomKeys.playback(code));
    }

    // HGETALL from a script comes back as a flat [field, value, field, value...] list
    private static Map<String, String> toMap(List<?> flat) {
        Map<String, String> map = new HashMap<>();
        if (flat != null) {
            for (int i = 0; i + 1 < flat.size(); i += 2) {
                map.put((String) flat.get(i), (String) flat.get(i + 1));
            }
        }
        return map;
    }

    private static Optional<PlaybackState> toState(Map<String, String> hash, long serverTime) {
        if (!hash.containsKey(URL)) {
            return Optional.empty();
        }
        VideoSource source = new VideoSource(
                VideoSourceType.valueOf(hash.get(TYPE)),
                hash.get(URL),
                emptyToNull(hash.get(VIDEO_ID)),
                emptyToNull(hash.get(TITLE)));

        return Optional.of(new PlaybackState(
                source,
                "1".equals(hash.get(PLAYING)),
                Long.parseLong(hash.get(POSITION_MS)),
                Double.parseDouble(hash.get(RATE)),
                Long.parseLong(hash.get(UPDATED_AT)),
                UUID.fromString(hash.get(UPDATED_BY)),
                Long.parseLong(hash.get(VERSION)),
                serverTime));
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
