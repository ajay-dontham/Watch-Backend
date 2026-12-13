package com.watchparty.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.convert.DurationStyle;

import java.time.Duration;

/**
 * How often one client may do things. Each limit is written as {@code <count>/<period>}, for example
 * {@code 10/1m}: at most 10 times per minute.
 * <p>
 * Limits on signing in and on room previews count per client address, because nobody is signed in
 * yet; the others count per signed-in user or guest. Behind a reverse proxy, set
 * {@code server.forward-headers-strategy} so the address is the visitor's and not the proxy's.
 *
 * @param enabled    false switches every limit off (tests do this)
 * @param signIn     sign-in attempts, per address and also per email address tried
 * @param signUp     accounts created
 * @param guest      guest sessions started
 * @param refresh    session refreshes (every page load makes one)
 * @param createRoom rooms created
 * @param joinRoom   rooms joined; this is also what limits guessing room codes
 * @param roomPreview rooms looked up by code before joining (public, so per address); a code that
 *                    does not exist also counts against {@code unknownRoom}
 * @param setVideo   videos chosen by link
 * @param upload     videos uploaded (a chunked upload counts once, when it starts)
 * @param uploadChunk pieces of chunked uploads sent (a 2 GB video is 256 of them)
 * @param unknownRoom room codes tried that do not exist, per address; once used up, every room
 *                    lookup from that address is refused until the period ends, so trying codes
 *                    cannot tell rooms that exist from ones that do not
 * @param chat       chat messages sent
 * @param playback   play, pause and seek commands (dragging the seek bar sends several a second)
 * @param addTrack   songs added to a music room's queue
 * @param resolveTrack song links looked up before being added (each may ask YouTube or Spotify)
 * @param lyrics     songs' lyrics looked up (each may ask the lyrics provider)
 * @param editQueue  songs removed from or moved in a music room's queue (moving a song ten places
 *                   down, one place at a time, is ten)
 */
@ConfigurationProperties(prefix = "app.rate-limit")
public record RateLimitProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10/1m") Limit signIn,
        @DefaultValue("5/10m") Limit signUp,
        @DefaultValue("30/10m") Limit guest,
        @DefaultValue("120/1m") Limit refresh,
        @DefaultValue("10/1m") Limit createRoom,
        @DefaultValue("30/1m") Limit joinRoom,
        @DefaultValue("30/1m") Limit roomPreview,
        @DefaultValue("20/1m") Limit setVideo,
        @DefaultValue("5/10m") Limit upload,
        @DefaultValue("600/1m") Limit uploadChunk,
        @DefaultValue("20/10m") Limit unknownRoom,
        @DefaultValue("10/10s") Limit chat,
        @DefaultValue("120/10s") Limit playback,
        @DefaultValue("30/1m") Limit addTrack,
        @DefaultValue("60/1m") Limit resolveTrack,
        @DefaultValue("30/1m") Limit lyrics,
        @DefaultValue("120/1m") Limit editQueue
) {

    /** At most {@code requests} per {@code period}. */
    public record Limit(int requests, Duration period) {

        public Limit {
            if (requests < 1 || period == null || period.isZero() || period.isNegative()) {
                throw new IllegalArgumentException("A rate limit needs a positive count and period");
            }
        }

        /** Parses {@code "10/1m"}. Spring uses this to read the limits from configuration. */
        public static Limit valueOf(String text) {
            String[] parts = text.trim().split("/");
            if (parts.length != 2) {
                throw new IllegalArgumentException("Write a rate limit as <count>/<period>, for example 10/1m: " + text);
            }
            return new Limit(Integer.parseInt(parts[0].trim()), DurationStyle.detectAndParse(parts[1].trim()));
        }
    }
}
