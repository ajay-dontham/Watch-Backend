package com.watchparty.backend.service;

import com.watchparty.backend.config.RateLimitProperties;
import com.watchparty.backend.config.RateLimitProperties.Limit;
import com.watchparty.backend.exception.RateLimitExceededException;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/**
 * Counts what clients do, in Redis, and refuses what goes over a limit.
 * <p>
 * Each limit is a fixed window: the first action starts a period, actions within it are counted,
 * and the count starts again when the period is over. Counting in Redis means a restart does not
 * reset the counts and several server processes would share them.
 */
@Service
public class RateLimiter {

    // KEYS: counter | ARGV: limit, periodMillis
    // Counts one more action. Returns 0 if it is allowed, otherwise the milliseconds until the period ends
    private static final RedisScript<Long> COUNT = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            local remaining = redis.call('PTTL', KEYS[1])
            if count == 1 or remaining < 0 then
              redis.call('PEXPIRE', KEYS[1], ARGV[2])
              remaining = tonumber(ARGV[2])
            end
            if count > tonumber(ARGV[1]) then
              return remaining
            end
            return 0
            """, Long.class);

    // KEYS: counter | ARGV: limit
    // Counts nothing. Returns 0 if the limit is not used up, otherwise the milliseconds until the period ends
    private static final RedisScript<Long> PEEK = RedisScript.of("""
            local count = tonumber(redis.call('GET', KEYS[1]) or '0')
            if count < tonumber(ARGV[1]) then
              return 0
            end
            local remaining = redis.call('PTTL', KEYS[1])
            if remaining < 1 then
              return 1
            end
            return remaining
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RateLimitProperties properties;

    public RateLimiter(StringRedisTemplate redis, RateLimitProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    public RateLimitProperties limits() {
        return properties;
    }

    /**
     * Counts one action and throws when it is one too many.
     *
     * @param action  a short name for what is limited, such as "chat"; part of the Redis key
     * @param subject who is doing it: a user id, or a client address for someone not signed in
     * @param tooMany what to tell them, such as "You are sending messages too quickly."
     */
    public void check(Limit limit, String action, Object subject, String tooMany) {
        if (!properties.enabled()) {
            return;
        }
        Long waitMillis = redis.execute(COUNT, List.of("ratelimit:" + action + ":" + subject),
                String.valueOf(limit.requests()), String.valueOf(limit.period().toMillis()));
        if (waitMillis != null && waitMillis > 0) {
            throw new RateLimitExceededException(tooMany, Duration.ofMillis(waitMillis));
        }
    }

    /**
     * Throws if the limit is already used up, without counting anything. For limits that count
     * only failures (see {@link #check}), checked before trying again.
     */
    public void ensureNotUsedUp(Limit limit, String action, Object subject, String tooMany) {
        if (!properties.enabled()) {
            return;
        }
        Long waitMillis = redis.execute(PEEK, List.of("ratelimit:" + action + ":" + subject),
                String.valueOf(limit.requests()));
        if (waitMillis != null && waitMillis > 0) {
            throw new RateLimitExceededException(tooMany, Duration.ofMillis(waitMillis));
        }
    }
}
