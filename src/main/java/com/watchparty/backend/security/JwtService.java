package com.watchparty.backend.security;

import com.watchparty.backend.config.JwtProperties;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

@Service
public class JwtService {

    private static final Logger log = LoggerFactory.getLogger(JwtService.class);

    private static final String CLAIM_TYPE = "type";
    private static final String CLAIM_NAME = "name";
    private static final String CLAIM_EMAIL = "email";
    private static final String TYPE_USER = "USER";
    private static final String TYPE_GUEST = "GUEST";

    private final SecretKey signingKey;
    private final JwtParser parser; // immutable and thread-safe, so build it once
    private final Duration userTokenTtl;
    private final Duration guestTokenTtl;

    public JwtService(JwtProperties properties) {
        this.signingKey = createSigningKey(properties.secret());
        this.parser = Jwts.parser().verifyWith(signingKey).build();
        this.userTokenTtl = properties.expiration();
        this.guestTokenTtl = properties.guestExpiration();
    }

    private static SecretKey createSigningKey(String secret) {
        if (secret == null || secret.isBlank()) {
            log.warn("JWT_SECRET is not set: using a random signing key. "
                    + "Issued tokens will become invalid after a restart. Set JWT_SECRET outside local development.");
            return Jwts.SIG.HS256.key().build();
        }
        return Keys.hmacShaKeyFor(Decoders.BASE64.decode(secret));
    }

    public Duration getUserTokenTtl() {
        return userTokenTtl;
    }

    public Duration getGuestTokenTtl() {
        return guestTokenTtl;
    }

    public String generateUserToken(UUID userId, String email, String displayName) {
        return baseToken(userId, TYPE_USER, displayName, userTokenTtl)
                .claim(CLAIM_EMAIL, email)
                .compact();
    }

    public String generateGuestToken(UUID guestId, String displayName) {
        return baseToken(guestId, TYPE_GUEST, displayName, guestTokenTtl).compact();
    }

    private JwtBuilder baseToken(UUID subject, String type, String displayName, Duration ttl) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(subject.toString())
                .claim(CLAIM_TYPE, type)
                .claim(CLAIM_NAME, displayName)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ttl)))
                .signWith(signingKey);
    }

    /**
     * Verifies the token's signature and expiry and returns who it belongs to,
     * or empty if the token is invalid, expired or malformed.
     */
    public Optional<UserPrincipal> parsePrincipal(String token) {
        try {
            Claims claims = parser.parseSignedClaims(token).getPayload();
            String subject = claims.getSubject();
            if (subject == null) {
                return Optional.empty();
            }

            String email = claims.get(CLAIM_EMAIL, String.class);
            String name = claims.get(CLAIM_NAME, String.class);
            boolean guest = TYPE_GUEST.equals(claims.get(CLAIM_TYPE, String.class));

            return Optional.of(new UserPrincipal(
                    UUID.fromString(subject),
                    name != null ? name : email,
                    email,
                    guest
            ));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
