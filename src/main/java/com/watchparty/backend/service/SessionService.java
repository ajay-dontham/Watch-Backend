package com.watchparty.backend.service;

import com.watchparty.backend.config.SessionProperties;
import com.watchparty.backend.model.Session;
import com.watchparty.backend.repository.SessionRepository;

import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Browser sessions. A session token is 256 random bits handed to the browser in an HttpOnly cookie;
 * the server keeps only its hash. Unlike the short-lived JWT access token, a session can be ended
 * on the server (sign out) and its lifetime restarts every time it is used.
 */
@Service
public class SessionService {

    private static final int TOKEN_BYTES = 32;

    private final SessionRepository sessionRepository;
    private final SessionProperties properties;
    private final SecureRandom random = new SecureRandom();

    public SessionService(SessionRepository sessionRepository, SessionProperties properties) {
        this.sessionRepository = sessionRepository;
        this.properties = properties;
    }

    /** Starts a session and returns its token, which exists only here and in the browser's cookie. */
    public String start(Session session) {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        sessionRepository.save(hash(token), session, properties.lifetime(session.guest()));
        return token;
    }

    /** The session behind a token, if it is still valid. Using a session restarts its lifetime. */
    public Optional<Session> resume(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String tokenHash = hash(token);
        Optional<Session> session = sessionRepository.find(tokenHash);
        session.ifPresent(found -> sessionRepository.extend(tokenHash, properties.lifetime(found.guest())));
        return session;
    }

    public void end(String token) {
        if (token != null && !token.isBlank()) {
            sessionRepository.delete(hash(token));
        }
    }

    private static String hash(String token) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha256.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
