package com.watchparty.backend.repository;

import com.watchparty.backend.model.MusicState;

import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Redis storage for a music room's queue and playback (a Hash, see {@link RoomKeys}): the state as
 * one JSON document and a revision. A change is read, worked out in Java, and written back only
 * if nobody else wrote in between (compare-and-set on the revision, in one Lua script); otherwise
 * the caller reads again and retries. So concurrent changes are applied one after another, as
 * with the rest of a room's data, while the queue's rules stay in readable, testable Java.
 * The music is deleted with its room (it is one of the room's lifecycle keys).
 */
@Repository
public class MusicRepository {

    private static final String STATE = "state";
    private static final String REVISION = "rev";

    // KEYS: room, music | ARGV: expectedRevision, stateJson, ttlSeconds
    // Returns 1 written, 0 if someone else wrote first, -1 if the room no longer exists
    private static final RedisScript<Long> COMPARE_AND_SET = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return -1
            end
            local revision = tonumber(redis.call('HGET', KEYS[2], 'rev') or '0')
            if revision ~= tonumber(ARGV[1]) then
              return 0
            end
            redis.call('HSET', KEYS[2], 'rev', revision + 1, 'state', ARGV[2])
            redis.call('EXPIRE', KEYS[2], ARGV[3])
            return 1
            """, Long.class);

    /** The stored state, and the revision a write must name. */
    public record Stored(MusicState state, long revision) {
    }

    public enum WriteResult { WRITTEN, CONFLICT, ROOM_GONE }

    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;

    public MusicRepository(StringRedisTemplate redis, JsonMapper jsonMapper) {
        this.redis = redis;
        this.jsonMapper = jsonMapper;
    }

    /** The room's music: an empty queue at revision 0 before anything was added. */
    public Stored find(String code) {
        HashOperations<String, String, String> hash = redis.opsForHash();
        Map<String, String> entries = hash.entries(RoomKeys.music(code));
        String json = entries.get(STATE);
        if (json == null) {
            return new Stored(MusicState.empty(), 0);
        }
        return new Stored(jsonMapper.readValue(json, MusicState.class), Long.parseLong(entries.get(REVISION)));
    }

    /** Writes the state if the stored revision is still {@code expectedRevision}. */
    public WriteResult write(String code, long expectedRevision, MusicState state, Duration ttl) {
        Long result = redis.execute(COMPARE_AND_SET, List.of(RoomKeys.room(code), RoomKeys.music(code)),
                String.valueOf(expectedRevision),
                jsonMapper.writeValueAsString(state.withServerTime(null)),
                String.valueOf(Math.max(1, ttl.toSeconds())));
        if (result == null || result < 0) {
            return WriteResult.ROOM_GONE;
        }
        return result == 1 ? WriteResult.WRITTEN : WriteResult.CONFLICT;
    }
}
