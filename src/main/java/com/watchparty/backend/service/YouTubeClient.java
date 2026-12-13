package com.watchparty.backend.service;

import java.net.URI;
import java.util.Optional;

/**
 * Asks the YouTube Data API (search and video details). An interface so tests can answer instead
 * of YouTube.
 */
public interface YouTubeClient {

    /** @param body the answer's body (at most a limited size), or null */
    record Answer(int status, String body) {
    }

    /** Empty when YouTube could not be reached or did not answer in time. */
    Optional<Answer> get(URI uri);
}
