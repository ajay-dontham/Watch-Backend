package com.watchparty.backend.service;

import com.watchparty.backend.dto.GuestLoginRequest;
import com.watchparty.backend.dto.GuestLoginResponse;
import com.watchparty.backend.dto.LoginRequest;
import com.watchparty.backend.dto.LoginResponse;
import com.watchparty.backend.dto.RegisterRequest;
import com.watchparty.backend.dto.SessionResponse;
import com.watchparty.backend.entity.User;
import com.watchparty.backend.model.Session;
import com.watchparty.backend.repository.UserRepository;
import com.watchparty.backend.security.JwtService;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuthService {

    private static final String TOKEN_TYPE = "Bearer";

    /**
     * The outcome of signing in: what to send back, plus the token of the browser session that was
     * started, which the controller puts in the HttpOnly session cookie.
     */
    public record SignedIn<T>(T response, String sessionToken) {
    }

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final SessionService sessionService;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, JwtService jwtService,
                       SessionService sessionService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.sessionService = sessionService;
    }

    @Transactional
    public UUID register(RegisterRequest request) {
        String email = normalizeEmail(request.email());

        if (userRepository.existsByEmail(email)) {
            throw emailAlreadyRegistered();
        }

        User user = new User();
        user.setDisplayName(request.displayName().trim());
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode(request.password()));

        try {
            // Flush now so a concurrent duplicate registration hits the unique constraint here
            return userRepository.saveAndFlush(user).getId();
        } catch (DataIntegrityViolationException e) {
            throw emailAlreadyRegistered();
        }
    }

    @Transactional(readOnly = true)
    public SignedIn<LoginResponse> login(LoginRequest request) {
        User user = userRepository.findByEmail(normalizeEmail(request.email()))
                .filter(u -> passwordEncoder.matches(request.password(), u.getPasswordHash()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid email or password"));

        LoginResponse response = new LoginResponse(
                jwtService.generateUserToken(user.getId(), user.getEmail(), user.getDisplayName()),
                TOKEN_TYPE,
                jwtService.getUserTokenTtl().toMillis(),
                user.getId(),
                user.getEmail(),
                user.getDisplayName()
        );
        return new SignedIn<>(response, sessionService.start(Session.ofUser(user.getId())));
    }

    // Guests get a fresh identity and a token; nothing is stored in the database
    public SignedIn<GuestLoginResponse> guestLogin(GuestLoginRequest request) {
        UUID guestId = UUID.randomUUID();
        String displayName = request.displayName().trim();

        GuestLoginResponse response = new GuestLoginResponse(
                jwtService.generateGuestToken(guestId, displayName),
                TOKEN_TYPE,
                jwtService.getGuestTokenTtl().toMillis(),
                guestId,
                displayName
        );
        return new SignedIn<>(response, sessionService.start(Session.ofGuest(guestId, displayName)));
    }

    /**
     * Issues a new access token for a browser session, keeping the same identity.
     * Empty if the session is unknown, expired or signed out, or its user no longer exists.
     */
    @Transactional(readOnly = true)
    public Optional<SessionResponse> refresh(String sessionToken) {
        return sessionService.resume(sessionToken).flatMap(session -> {
            if (session.guest()) {
                return Optional.of(new SessionResponse(
                        jwtService.generateGuestToken(session.subjectId(), session.displayName()),
                        TOKEN_TYPE,
                        jwtService.getGuestTokenTtl().toMillis(),
                        session.subjectId(),
                        session.displayName(),
                        null,
                        true));
            }

            Optional<User> user = userRepository.findById(session.subjectId());
            if (user.isEmpty()) {
                sessionService.end(sessionToken); // the account was deleted
            }
            return user.map(found -> new SessionResponse(
                    jwtService.generateUserToken(found.getId(), found.getEmail(), found.getDisplayName()),
                    TOKEN_TYPE,
                    jwtService.getUserTokenTtl().toMillis(),
                    found.getId(),
                    found.getDisplayName(),
                    found.getEmail(),
                    false));
        });
    }

    /** Ends the browser session. Access tokens already issued simply run out (15 minutes for users). */
    public void logout(String sessionToken) {
        sessionService.end(sessionToken);
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static ResponseStatusException emailAlreadyRegistered() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Email is already registered");
    }
}
