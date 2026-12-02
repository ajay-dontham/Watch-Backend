package com.watchparty.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Browser sessions: the HttpOnly cookie that lets a signed-in browser get new access tokens.
 *
 * @param userLifetime   how long a registered user stays signed in without visiting; every refresh restarts it
 * @param guestLifetime  the same for guests
 * @param cookieSecure   send the cookie over HTTPS only; must be true in production
 * @param cookieSameSite Lax when frontend and API share a site (also localhost on any port);
 *                       None (with cookieSecure) when they are on different sites
 */
@ConfigurationProperties(prefix = "app.session")
public record SessionProperties(
        @DefaultValue("30d") Duration userLifetime,
        @DefaultValue("12h") Duration guestLifetime,
        @DefaultValue("false") boolean cookieSecure,
        @DefaultValue("Lax") String cookieSameSite
) {

    public Duration lifetime(boolean guest) {
        return guest ? guestLifetime : userLifetime;
    }
}
