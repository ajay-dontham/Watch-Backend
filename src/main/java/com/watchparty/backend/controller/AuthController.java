package com.watchparty.backend.controller;

import com.watchparty.backend.dto.GuestLoginRequest;
import com.watchparty.backend.dto.GuestLoginResponse;
import com.watchparty.backend.dto.LoginRequest;
import com.watchparty.backend.dto.LoginResponse;
import com.watchparty.backend.dto.RegisterRequest;
import com.watchparty.backend.dto.RegisterResponse;
import com.watchparty.backend.dto.SessionResponse;
import com.watchparty.backend.security.SessionCookie;
import com.watchparty.backend.service.AuthService;
import com.watchparty.backend.service.AuthService.SignedIn;
import com.watchparty.backend.service.RateLimiter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;

/**
 * Signing in gives the client two things: a short-lived access token in the response body (sent as
 * {@code Authorization: Bearer} on API calls and in the STOMP CONNECT frame), and a session in an
 * HttpOnly cookie that only {@code /refresh} and {@code /logout} read.
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final String TOO_MANY_ATTEMPTS = "Too many attempts.";

    private final AuthService authService;
    private final SessionCookie sessionCookie;
    private final RateLimiter rateLimiter;

    public AuthController(AuthService authService, SessionCookie sessionCookie, RateLimiter rateLimiter) {
        this.authService = authService;
        this.sessionCookie = sessionCookie;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public RegisterResponse register(@Valid @RequestBody RegisterRequest request, HttpServletRequest http) {
        rateLimiter.check(rateLimiter.limits().signUp(), "sign-up", http.getRemoteAddr(),
                "Too many accounts were created from here.");
        return new RegisterResponse("User registered successfully", authService.register(request));
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        // Per address: one visitor trying many accounts. Per account: many addresses trying one.
        rateLimiter.check(rateLimiter.limits().signIn(), "sign-in", http.getRemoteAddr(), TOO_MANY_ATTEMPTS);
        rateLimiter.check(rateLimiter.limits().signIn(), "sign-in-as",
                request.email().trim().toLowerCase(Locale.ROOT), TOO_MANY_ATTEMPTS);

        SignedIn<LoginResponse> signedIn = authService.login(request);
        return withCookie(sessionCookie.create(signedIn.sessionToken(), false), signedIn.response());
    }

    // Join (or host) watch parties without an account
    @PostMapping("/guest")
    public ResponseEntity<GuestLoginResponse> guest(@Valid @RequestBody GuestLoginRequest request,
                                                    HttpServletRequest http) {
        rateLimiter.check(rateLimiter.limits().guest(), "guest", http.getRemoteAddr(),
                "Too many guests entered from here.");
        SignedIn<GuestLoginResponse> signedIn = authService.guestLogin(request);
        return withCookie(sessionCookie.create(signedIn.sessionToken(), true), signedIn.response());
    }

    /**
     * Exchanges the session cookie for a new access token. Clients call it when a page loads
     * (to restore the signed-in state) and shortly before the access token expires.
     */
    @PostMapping("/refresh")
    public ResponseEntity<SessionResponse> refresh(
            @CookieValue(name = SessionCookie.NAME, required = false) String sessionToken,
            HttpServletRequest http) {
        rateLimiter.check(rateLimiter.limits().refresh(), "refresh", http.getRemoteAddr(), "Too many requests.");
        return authService.refresh(sessionToken)
                // Send the cookie again so its lifetime restarts in the browser too
                .map(session -> withCookie(sessionCookie.create(sessionToken, session.guest()), session))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .header(HttpHeaders.SET_COOKIE, sessionCookie.clear().toString())
                        .build());
    }

    /** Ends the session on the server and deletes the cookie. Safe to call when not signed in. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(
            @CookieValue(name = SessionCookie.NAME, required = false) String sessionToken) {
        authService.logout(sessionToken);
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, sessionCookie.clear().toString())
                .build();
    }

    private static <T> ResponseEntity<T> withCookie(ResponseCookie cookie, T body) {
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(body);
    }
}
