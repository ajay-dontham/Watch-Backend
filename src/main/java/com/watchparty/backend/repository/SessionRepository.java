package com.watchparty.backend.repository;

import com.watchparty.backend.model.Session;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Optional;

/**
 * Redis storage for browser sessions: {@code session:<SHA-256 of the session token>} -> session JSON.
 * Only the hash is stored, so reading Redis never reveals a usable token.
 */
@Repository
public class SessionRepository {

    private static final String KEY_PREFIX = "session:";

    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;

    public SessionRepository(StringRedisTemplate redis, JsonMapper jsonMapper) {
        this.redis = redis;
        this.jsonMapper = jsonMapper;
    }

    public void save(String tokenHash, Session session, Duration lifetime) {
        redis.opsForValue().set(KEY_PREFIX + tokenHash, jsonMapper.writeValueAsString(session), lifetime);
    }

    public Optional<Session> find(String tokenHash) {
        return Optional.ofNullable(redis.opsForValue().get(KEY_PREFIX + tokenHash))
                .map(json -> jsonMapper.readValue(json, Session.class));
    }

    /** Restarts the session's lifetime. */
    public void extend(String tokenHash, Duration lifetime) {
        redis.expire(KEY_PREFIX + tokenHash, lifetime);
    }

    public void delete(String tokenHash) {
        redis.delete(KEY_PREFIX + tokenHash);
    }
}
