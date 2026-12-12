package com.watchparty.backend.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.time.Duration;
import java.util.List;

/**
 * Lets the browser frontend (served from another origin) call the REST API.
 * <p>
 * API calls authenticate with the Authorization header, so cookies are not accepted on them.
 * The only exception is {@code /api/auth/**}, where the browser must be allowed to send and
 * receive the session cookie. Because of that, production must list its exact frontend origins
 * in {@code app.cors.allowed-origin-patterns}: any origin allowed here can use a visitor's session.
 */
@Configuration
public class CorsConfig {

    @Bean
    public CorsConfigurationSource corsConfigurationSource(CorsProperties properties) {
        CorsConfiguration api = corsFor(properties);

        CorsConfiguration auth = corsFor(properties);
        auth.setAllowCredentials(true);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/auth/**", auth);
        source.registerCorsConfiguration("/api/**", api);
        source.registerCorsConfiguration("/actuator/**", api);
        return source;
    }

    private static CorsConfiguration corsFor(CorsProperties properties) {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOriginPatterns(properties.allowedOriginPatterns());
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        // Content-Digest: the SHA-256 of an upload chunk, which the server checks
        cors.setAllowedHeaders(List.of(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE, "Content-Digest"));
        // Retry-After: how long a client that was refused for going too fast should wait (429)
        cors.setExposedHeaders(List.of(HttpHeaders.LOCATION, HttpHeaders.RETRY_AFTER));
        cors.setMaxAge(Duration.ofHours(1)); // browsers may cache the preflight answer
        return cors;
    }
}
