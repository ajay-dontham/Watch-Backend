package com.watchparty.backend.service;

import java.net.URI;
import java.util.Optional;

/**
 * Reads an official oEmbed endpoint (YouTube's or Spotify's): the provider's public description
 * of a song or video, without any key. Only {@link TrackMetadataService} calls it, with endpoints
 * it builds itself on fixed hosts, so a pasted link can never make this server fetch an address
 * of someone's choosing.
 */
public interface OEmbedClient {

    /**
     * The answer of an oEmbed endpoint.
     *
     * @param status       the HTTP status
     * @param title        the {@code title} field, when there is one
     * @param authorName   the {@code author_name} field (a YouTube channel), when there is one
     * @param thumbnailUrl the {@code thumbnail_url} field, when there is one
     */
    record Answer(int status, String title, String authorName, String thumbnailUrl) {
    }

    /** Empty when the provider could not be reached or did not answer in time. */
    Optional<Answer> fetch(URI endpoint);
}
