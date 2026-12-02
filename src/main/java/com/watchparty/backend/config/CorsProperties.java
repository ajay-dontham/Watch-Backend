package com.watchparty.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

/**
 * @param allowedOriginPatterns origins of the web frontends allowed to call the REST API and open the
 *                              WebSocket, e.g. {@code https://watchparty.example.com}. The default
 *                              allows a frontend dev server on any local port.
 */
@ConfigurationProperties(prefix = "app.cors")
public record CorsProperties(
        @DefaultValue({"http://localhost:*", "http://127.0.0.1:*"}) List<String> allowedOriginPatterns
) {
}
