package com.watchparty.backend.service;

import java.net.URI;
import java.util.Optional;

/** One GET to LRCLIB's API. Replaced by a stand-in in tests, so they never depend on the internet. */
public interface LrclibClient {

    /**
     * @param body              the answer's body (at most a limited size), or null
     * @param retryAfterSeconds for a 429: how long LRCLIB asks to be left alone; null otherwise
     */
    record Answer(int status, String body, Long retryAfterSeconds) {
    }

    /** Empty when LRCLIB could not be reached or did not answer in time. */
    Optional<Answer> get(URI uri);
}
