package com.watchparty.backend.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Where a track plays from. The server stores and shares this reference only: it never downloads,
 * proxies or converts music from a provider, so every listener's browser plays it from its source,
 * through that provider's own player where it has one.
 *
 * @param url        the canonical link (for UPLOAD: a path on this backend)
 * @param providerId the provider's id for the song: the YouTube video id or the Spotify track id
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TrackSource(TrackProvider provider, String url, String providerId) {
}
