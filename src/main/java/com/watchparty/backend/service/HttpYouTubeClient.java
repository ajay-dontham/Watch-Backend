package com.watchparty.backend.service;

import com.watchparty.backend.config.MusicProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * {@link YouTubeClient} over HTTPS with the JDK's client: the whole exchange within the metadata
 * timeout, no redirects followed, at most {@value #MAX_BODY_BYTES} bytes read. The address carries
 * the API key, so it is never logged.
 */
@Component
public class HttpYouTubeClient implements YouTubeClient {

    private static final Logger log = LoggerFactory.getLogger(HttpYouTubeClient.class);
    static final int MAX_BODY_BYTES = 256 * 1024;

    private final HttpClient http;
    private final MusicProperties properties;

    public HttpYouTubeClient(MusicProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.metadataTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public Optional<Answer> get(URI uri) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(properties.metadataTimeout())
                .header("Accept", "application/json")
                .GET()
                .build();
        Optional<BoundedHttp.Answer> answer = BoundedHttp.exchange(http, request, MAX_BODY_BYTES,
                properties.metadataTimeout());
        if (answer.isEmpty()) {
            log.debug("YouTube could not be asked ({})", uri.getPath());
            return Optional.empty();
        }
        return Optional.of(new Answer(answer.get().status(), new String(answer.get().body(), StandardCharsets.UTF_8)));
    }
}
