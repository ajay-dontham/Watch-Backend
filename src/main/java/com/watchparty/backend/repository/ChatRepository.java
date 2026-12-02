package com.watchparty.backend.repository;

import com.watchparty.backend.model.ChatMessage;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;

/**
 * Redis storage for a room's recent chat messages (a capped List, see {@link RoomKeys}).
 * The history lives and dies with the room.
 */
@Repository
public class ChatRepository {

    // KEYS: room, chat | ARGV: messageJson, maxMessages, ttlSeconds
    // Appends a message and drops the oldest ones beyond the cap. Returns 0 if the room is gone
    private static final RedisScript<Long> APPEND_MESSAGE = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
              return 0
            end
            redis.call('RPUSH', KEYS[2], ARGV[1])
            redis.call('LTRIM', KEYS[2], -tonumber(ARGV[2]), -1)
            redis.call('EXPIRE', KEYS[2], ARGV[3])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;

    public ChatRepository(StringRedisTemplate redis, JsonMapper jsonMapper) {
        this.redis = redis;
        this.jsonMapper = jsonMapper;
    }

    /** Stores a message, keeping only the newest {@code maxMessages}. Returns false if the room no longer exists. */
    public boolean append(String code, ChatMessage message, int maxMessages, Duration ttl) {
        Long result = redis.execute(APPEND_MESSAGE, List.of(RoomKeys.room(code), RoomKeys.chat(code)),
                jsonMapper.writeValueAsString(message),
                String.valueOf(maxMessages),
                String.valueOf(Math.max(1, ttl.toSeconds())));
        return result != null && result == 1L;
    }

    /** Recent messages, oldest first. */
    public List<ChatMessage> findRecent(String code) {
        List<String> messages = redis.opsForList().range(RoomKeys.chat(code), 0, -1);
        if (messages == null) {
            return List.of();
        }
        return messages.stream().map(json -> jsonMapper.readValue(json, ChatMessage.class)).toList();
    }
}
