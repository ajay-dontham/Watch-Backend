package com.watchparty.backend.service;

import com.watchparty.backend.config.MusicProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.Optional;

/**
 * {@link OEmbedClient} over HTTPS with the JDK's client: short timeouts (a slow provider must not
 * hold a request thread for long), no redirects followed (the endpoint is the only address ever
 * contacted), and at most {@value #MAX_BODY_BYTES} bytes read from an answer.
 */
@Component
public class HttpOEmbedClient implements OEmbedClient {

    private static final Logger log = LoggerFactory.getLogger(HttpOEmbedClient.class);
    static final int MAX_BODY_BYTES = 64 * 1024;

    private final HttpClient http;
    private final JsonMapper jsonMapper;
    private final MusicProperties properties;

    public HttpOEmbedClient(JsonMapper jsonMapper, MusicProperties properties) {
        this.jsonMapper = jsonMapper;
        this.properties = properties;
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.metadataTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public Optional<Answer> fetch(URI endpoint) {
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(properties.metadataTimeout())
                .header("Accept", "application/json")
                .header("User-Agent", "WatchParty/1.0")
                .GET()
                .build();
        // The whole exchange within the timeout, and an answer of at most MAX_BODY_BYTES
        Optional<BoundedHttp.Answer> answer = BoundedHttp.exchange(http, request, MAX_BODY_BYTES,
                properties.metadataTimeout());
        if (answer.isEmpty()) {
            log.debug("oEmbed lookup failed: {}", endpoint.getHost());
            return Optional.empty();
        }
        if (answer.get().status() != 200) {
            return Optional.of(new Answer(answer.get().status(), null, null, null));
        }
        try {
            JsonNode json = jsonMapper.readTree(answer.get().body());
            return Optional.of(new Answer(200, text(json, "title"), text(json, "author_name"),
                    text(json, "thumbnail_url")));
        } catch (RuntimeException e) {
            log.debug("oEmbed answer could not be read: {}", endpoint.getHost(), e);
            return Optional.empty();
        }
    }

    private static String text(JsonNode json, String field) {
        JsonNode value = json.get(field);
        return value != null && value.isString() ? value.stringValue() : null;
    }
}
