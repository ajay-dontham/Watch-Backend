package com.watchparty.backend.security;

import com.watchparty.backend.config.SessionProperties;

import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * The cookie that carries the session token.
 * <ul>
 *   <li>HttpOnly: page scripts cannot read it, so cross-site scripting cannot steal the session.</li>
 *   <li>Path /api/auth: the browser sends it only to the refresh and logout endpoints,
 *       never with ordinary API calls, uploads or video requests.</li>
 *   <li>SameSite: other websites cannot make the browser send it.</li>
 * </ul>
 */
@Component
public class SessionCookie {

    public static final String NAME = "watchparty_session";
    private static final String PATH = "/api/auth";

    private final SessionProperties properties;

    public SessionCookie(SessionProperties properties) {
        this.properties = properties;
    }

    public ResponseCookie create(String sessionToken, boolean guest) {
        return build(sessionToken, properties.lifetime(guest));
    }

    /** Tells the browser to delete the cookie. */
    public ResponseCookie clear() {
        return build("", Duration.ZERO);
    }

    private ResponseCookie build(String value, Duration maxAge) {
        return ResponseCookie.from(NAME, value)
                .httpOnly(true)
                .secure(properties.cookieSecure())
                .sameSite(properties.cookieSameSite())
                .path(PATH)
                .maxAge(maxAge)
                .build();
    }
}
