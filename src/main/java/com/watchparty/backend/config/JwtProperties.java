package com.watchparty.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param secret          Base64 HMAC key (at least 32 bytes); blank means a random key per startup
 * @param expiration      lifetime of registered-user tokens
 * @param guestExpiration lifetime of guest tokens (guests cannot log in again, so this is longer)
 */
@ConfigurationProperties(prefix = "app.jwt")
public record JwtProperties(
        String secret,
        @DefaultValue("15m") Duration expiration,
        @DefaultValue("12h") Duration guestExpiration
) {
}
