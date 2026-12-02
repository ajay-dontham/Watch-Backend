package com.watchparty.backend.exception;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;

/**
 * Someone did something more often than allowed. Over REST it becomes a 429 answer with a
 * {@code Retry-After} header; over the WebSocket its message is sent to the sender's error queue.
 */
public class RateLimitExceededException extends ResponseStatusException {

    private final long retryAfterSeconds;

    public RateLimitExceededException(String what, Duration retryAfter) {
        this(what, Math.max(1, (retryAfter.toMillis() + 999) / 1000)); // rounded up
    }

    private RateLimitExceededException(String what, long retryAfterSeconds) {
        super(HttpStatus.TOO_MANY_REQUESTS, what + " Try again in " + describe(retryAfterSeconds) + ".");
        this.retryAfterSeconds = retryAfterSeconds;
    }

    @Override
    public HttpHeaders getHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        return headers;
    }

    private static String describe(long seconds) {
        if (seconds < 90) {
            return seconds == 1 ? "1 second" : seconds + " seconds";
        }
        long minutes = (seconds + 59) / 60;
        return minutes + " minutes";
    }
}
