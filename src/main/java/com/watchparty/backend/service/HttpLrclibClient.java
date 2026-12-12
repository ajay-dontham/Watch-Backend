package com.watchparty.backend.service;

import com.watchparty.backend.config.LyricsProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * {@link LrclibClient} over HTTPS with the JDK's client: the whole exchange within the timeout, no
 * redirects followed (the fixed API address is the only one ever contacted), an answer of at most
 * {@value #MAX_BODY_BYTES} bytes, and the User-Agent LRCLIB asks every client to send.
 */
@Component
public class HttpLrclibClient implements LrclibClient {

    private static final Logger log = LoggerFactory.getLogger(HttpLrclibClient.class);
    /** A search answers up to 20 songs, each with its lyrics twice (timed and plain). */
    static final int MAX_BODY_BYTES = 1024 * 1024;

    private final HttpClient http;
    private final LyricsProperties properties;

    public HttpLrclibClient(LyricsProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder()
                .connectTimeout(properties.timeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public Optional<Answer> get(URI uri) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(properties.timeout())
                .header("Accept", "application/json")
                .header("User-Agent", properties.userAgent())
                .GET()
                .build();
        Optional<BoundedHttp.Answer> answer = BoundedHttp.exchange(http, request, MAX_BODY_BYTES, properties.timeout());
        if (answer.isEmpty()) {
            log.debug("LRCLIB could not be asked: {}", uri.getPath());
            return Optional.empty();
        }
        Long retryAfter = answer.get().headers().firstValue("Retry-After")
                .flatMap(HttpLrclibClient::seconds).orElse(null);
        String text = answer.get().status() == 200 ? new String(answer.get().body(), StandardCharsets.UTF_8) : null;
        return Optional.of(new Answer(answer.get().status(), text, retryAfter));
    }

    private static Optional<Long> seconds(String value) {
        try {
            return Optional.of(Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return Optional.empty(); // an HTTP date: the caller's default wait applies
        }
    }
}
