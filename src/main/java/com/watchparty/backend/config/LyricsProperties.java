package com.watchparty.backend.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Looking up a song's lyrics (see {@link com.watchparty.backend.service.LyricsService}).
 *
 * @param enabled              false: every song simply has no lyrics, and the provider is never asked
 * @param timeout              how long one request to the provider may take, all of it. LRCLIB can be
 *                             slow for a song it has not been asked about lately (measured
 *                             12 December 2026: 0.4 s to 15 s)
 * @param maxRequestsPerMinute how many requests this server sends the provider in a minute, at most,
 *                             whoever asks: LRCLIB allows about 45 a minute per address to clients
 *                             that do not name themselves (90 to those that do), and asks to be
 *                             left alone for a while when that is exceeded. Beyond it, lyrics are
 *                             "unavailable" until the minute has passed
 * @param userAgent            how the app introduces itself to the provider. LRCLIB asks every client
 *                             to name itself with its version and a homepage or email address, for
 *                             example {@code WatchParty/1.0 (https://example.com)}; set
 *                             {@code LYRICS_USER_AGENT}
 */
@Validated
@ConfigurationProperties(prefix = "app.lyrics")
public record LyricsProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10s") Duration timeout,
        @DefaultValue("40") @Min(1) int maxRequestsPerMinute,
        @DefaultValue("WatchParty/1.0") @NotBlank String userAgent
) {
}
