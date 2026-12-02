package com.watchparty.backend;

import com.watchparty.backend.repository.UserRepository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of browser sessions: the HttpOnly cookie set at sign-in, refreshing access tokens
 * with it, and signing out. Needs the local PostgreSQL and Redis; uses Redis database 11 and removes
 * the accounts it registers.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=11"
})
class AuthSessionIntegrationTest extends AbstractRoomIntegrationTest {

    private static final String COOKIE = "watchparty_session";
    private static final String PASSWORD = "correct horse battery";
    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private StringRedisTemplate redis;

    private final List<String> registeredEmails = new ArrayList<>();

    @AfterEach
    void removeRegisteredAccounts() {
        registeredEmails.forEach(email -> userRepository.findByEmail(email).ifPresent(userRepository::delete));
    }

    @Test
    void signingInStartsASessionThatKeepsIssuingAccessTokens() {
        String email = register("Asha");
        ResponseEntity<Map<String, Object>> login = login(email);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);

        // The session travels in a cookie that scripts cannot read and that only /api/auth receives
        String setCookie = login.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).startsWith(COOKIE + "=")
                .contains("HttpOnly").contains("Path=/api/auth").contains("SameSite=Lax").contains("Max-Age=2592000");
        String session = sessionToken(login);
        assertThat(login.getBody().toString()).as("the session token is never in a response body").doesNotContain(session);

        ResponseEntity<Map<String, Object>> refreshed = refresh(session);
        assertThat(refreshed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refreshed.getBody())
                .containsEntry("userId", login.getBody().get("userId"))
                .containsEntry("email", email)
                .containsEntry("displayName", "Asha")
                .containsEntry("guest", false)
                .containsEntry("tokenType", "Bearer")
                .containsEntry("expiresIn", 900_000);
        assertThat(sessionToken(refreshed)).as("the cookie is renewed, not replaced").isEqualTo(session);

        // The new access token is a working one
        String accessToken = (String) refreshed.getBody().get("accessToken");
        assertThat(createRoom(accessToken)).hasSize(6);
    }

    @Test
    void refreshingWithoutAValidSessionIsRejected() {
        ResponseEntity<Map<String, Object>> noCookie = refresh(null);
        assertThat(noCookie.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<Map<String, Object>> unknown = refresh("made-up-session-token");
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unknown.getHeaders().getFirst(HttpHeaders.SET_COOKIE))
                .as("a dead cookie is removed from the browser").startsWith(COOKIE + "=;").contains("Max-Age=0");

        // An access token is not a session
        String accessToken = (String) login(register("Ravi")).getBody().get("accessToken");
        assertThat(refresh(accessToken).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void signingOutEndsTheSession() {
        String session = sessionToken(login(register("Meera")));
        assertThat(refresh(session).getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<Void> logout = logout(session);
        assertThat(logout.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(logout.getHeaders().getFirst(HttpHeaders.SET_COOKIE)).startsWith(COOKIE + "=;").contains("Max-Age=0");

        assertThat(refresh(session).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(logout(null).getStatusCode()).as("signing out twice is harmless").isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    void guestsKeepTheirIdentityWhenTheirTokenIsRefreshed() {
        ResponseEntity<Map<String, Object>> guest = http.post().uri("/api/auth/guest")
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("displayName", "Guest Gita"))
                .retrieve().toEntity(JSON);
        assertThat(guest.getHeaders().getFirst(HttpHeaders.SET_COOKIE)).contains("HttpOnly").contains("Max-Age=43200");

        ResponseEntity<Map<String, Object>> refreshed = refresh(sessionToken(guest));

        assertThat(refreshed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refreshed.getBody())
                .containsEntry("userId", guest.getBody().get("guestId"))
                .containsEntry("displayName", "Guest Gita")
                .containsEntry("guest", true)
                .containsEntry("expiresIn", 43_200_000)
                .doesNotContainKey("email");
        assertThat(createRoom((String) refreshed.getBody().get("accessToken"))).hasSize(6);
    }

    @Test
    void theSessionOfADeletedAccountStopsWorking() {
        String email = register("Gone");
        String session = sessionToken(login(email));
        assertThat(redis.hasKey(redisKey(session))).isTrue();

        userRepository.findByEmail(email).ifPresent(userRepository::delete);

        assertThat(refresh(session).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(redis.hasKey(redisKey(session))).as("and it is forgotten").isFalse();
    }

    @Test
    void onlyAHashOfTheSessionTokenIsStored() {
        String session = sessionToken(login(register("Hash")));

        Set<String> keys = redis.keys("session:*");
        assertThat(keys).contains(redisKey(session)).noneMatch(key -> key.contains(session));
        assertThat(redis.opsForValue().multiGet(keys)).noneMatch(value -> value.contains(session));
    }

    @Test
    void browsersMaySendTheSessionCookieOnlyFromAllowedOriginsAndOnlyToAuthEndpoints() {
        String frontend = "http://localhost:5173";

        HttpHeaders authPreflight = preflight("/api/auth/refresh", frontend).getHeaders();
        assertThat(authPreflight.getAccessControlAllowOrigin()).isEqualTo(frontend);
        assertThat(authPreflight.getAccessControlAllowCredentials()).isTrue();

        // Ordinary API calls use the Authorization header; cookies are not accepted there
        HttpHeaders apiPreflight = preflight("/api/rooms", frontend).getHeaders();
        assertThat(apiPreflight.getAccessControlAllowOrigin()).isEqualTo(frontend);
        assertThat(apiPreflight.getAccessControlAllowCredentials()).isFalse();

        // Another website cannot use a visitor's session
        String session = sessionToken(login(register("Target")));
        ResponseEntity<Void> foreign = http.post().uri("/api/auth/refresh")
                .header(HttpHeaders.ORIGIN, "https://evil.example")
                .header(HttpHeaders.COOKIE, COOKIE + "=" + session)
                .retrieve().onStatus(status -> true, (request, response) -> { }).toBodilessEntity();
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ---- helpers ------------------------------------------------------------------------

    private String register(String displayName) {
        String email = "session-test-" + UUID.randomUUID() + "@example.com";
        registeredEmails.add(email);
        post("/api/auth/register", null, Map.of("displayName", displayName, "email", email, "password", PASSWORD));
        return email;
    }

    private ResponseEntity<Map<String, Object>> login(String email) {
        return http.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("email", email, "password", PASSWORD))
                .retrieve().toEntity(JSON);
    }

    private ResponseEntity<Map<String, Object>> refresh(String sessionToken) {
        return withSession(http.post().uri("/api/auth/refresh"), sessionToken).retrieve()
                .onStatus(status -> true, (request, response) -> { })
                .toEntity(JSON);
    }

    private ResponseEntity<Void> logout(String sessionToken) {
        return withSession(http.post().uri("/api/auth/logout"), sessionToken).retrieve().toBodilessEntity();
    }

    private ResponseEntity<Void> preflight(String path, String origin) {
        return http.method(HttpMethod.OPTIONS).uri(path)
                .header(HttpHeaders.ORIGIN, origin)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .retrieve().toBodilessEntity();
    }

    private static RestClient.RequestBodySpec withSession(RestClient.RequestBodySpec request, String sessionToken) {
        if (sessionToken != null) {
            request.header(HttpHeaders.COOKIE, COOKIE + "=" + sessionToken);
        }
        return request;
    }

    /** Where the server keeps a session: under the SHA-256 of its token. */
    private static String redisKey(String sessionToken) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sessionToken.getBytes(StandardCharsets.UTF_8));
            return "session:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The session token from a response's Set-Cookie header. */
    private static String sessionToken(ResponseEntity<?> response) {
        String setCookie = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).as("Set-Cookie header").isNotNull();
        return setCookie.substring(setCookie.indexOf('=') + 1, setCookie.indexOf(';'));
    }
}
