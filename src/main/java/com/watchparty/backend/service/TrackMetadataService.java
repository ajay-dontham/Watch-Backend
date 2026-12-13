package com.watchparty.backend.service;

import com.watchparty.backend.config.MusicProperties;
import com.watchparty.backend.model.TrackProvider;
import com.watchparty.backend.service.MusicLinkResolver.MusicLink;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * What is known about a song before it joins a queue, from its provider's official, keyless
 * oEmbed endpoint (YouTube's, Spotify's), or from the file name of a direct link.
 * <p>
 * Measured on 8 December 2026: YouTube answers title, channel and thumbnail, and 404 for a video
 * that does not exist; Spotify answers the song's title and cover only (no artist, no length) and
 * 404 for an unknown track. A provider that cannot be reached does not stop a song from being
 * added: it then has a plain title, and its player shows the rest.
 * <p>
 * Answers are cached in Redis ({@code music:meta:<provider>:<id>}) so the same song pasted twice
 * asks the provider once.
 */
@Service
public class TrackMetadataService {

    /** What a lookup found. */
    public enum Status {
        FOUND,
        /** The provider says the song does not exist (or is private). */
        NOT_FOUND,
        /** The provider says its owner does not allow it to be played on other sites. */
        NOT_EMBEDDABLE,
        /** The provider could not be asked: the details are a fallback. */
        UNAVAILABLE
    }

    public record Details(String title, String artist, String artworkUrl) {
    }

    public record Lookup(Status status, Details details) {
    }

    static final int MAX_TEXT_LENGTH = 200;
    private static final Duration NEGATIVE_TTL = Duration.ofHours(1);
    // Artwork is shown to every listener: only from the providers' own image hosts, over https
    private static final Set<String> ARTWORK_HOST_SUFFIXES = Set.of(".ytimg.com", ".ggpht.com",
            ".spotifycdn.com", ".scdn.co");

    private final OEmbedClient oEmbed;
    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;
    private final MusicProperties properties;

    public TrackMetadataService(OEmbedClient oEmbed, StringRedisTemplate redis, JsonMapper jsonMapper,
                                MusicProperties properties) {
        this.oEmbed = oEmbed;
        this.redis = redis;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
    }

    public Lookup lookup(MusicLink link) {
        return switch (link.provider()) {
            case YOUTUBE, YOUTUBE_MUSIC -> cached(link, () -> ask(
                    "https://www.youtube.com/oembed?format=json&url="
                            + encode("https://www.youtube.com/watch?v=" + link.providerId()),
                    fallback(link)));
            case SPOTIFY -> cached(link, () -> ask(
                    "https://open.spotify.com/oembed?url=" + encode(link.url()), fallback(link)));
            case DIRECT_URL -> new Lookup(Status.FOUND, new Details(titleFromFile(link.url()), null, null));
            default -> new Lookup(Status.UNAVAILABLE, fallback(link));
        };
    }

    private Lookup cached(MusicLink link, Supplier<Lookup> fresh) {
        // YouTube and YouTube Music share video ids, and so their details
        TrackProvider provider = link.provider() == TrackProvider.YOUTUBE_MUSIC ? TrackProvider.YOUTUBE : link.provider();
        String key = "music:meta:" + provider.name() + ":" + link.providerId();
        String stored = redis.opsForValue().get(key);
        if (stored != null) {
            return jsonMapper.readValue(stored, Lookup.class);
        }
        Lookup lookup = fresh.get();
        if (lookup.status() != Status.UNAVAILABLE) {
            Duration ttl = lookup.status() == Status.FOUND ? properties.metadataCacheTtl() : NEGATIVE_TTL;
            redis.opsForValue().set(key, jsonMapper.writeValueAsString(lookup), ttl);
        }
        return lookup;
    }

    private Lookup ask(String endpoint, Details fallback) {
        Optional<OEmbedClient.Answer> answer = oEmbed.fetch(URI.create(endpoint));
        if (answer.isEmpty()) {
            return new Lookup(Status.UNAVAILABLE, fallback);
        }
        int status = answer.get().status();
        if (status == 404 || status == 400) {
            return new Lookup(Status.NOT_FOUND, fallback);
        }
        if (status == 401 || status == 403) {
            return new Lookup(Status.NOT_EMBEDDABLE, fallback);
        }
        if (status != 200) {
            return new Lookup(Status.UNAVAILABLE, fallback);
        }
        String title = clean(answer.get().title());
        return new Lookup(Status.FOUND, new Details(
                title != null ? title : fallback.title(),
                artistFrom(answer.get().authorName()),
                artwork(answer.get().thumbnailUrl())));
    }

    private static Details fallback(MusicLink link) {
        String title = switch (link.provider()) {
            case YOUTUBE -> "YouTube video";
            case YOUTUBE_MUSIC -> "YouTube Music song";
            case SPOTIFY -> "Spotify song";
            default -> null;
        };
        return new Details(title, null, null);
    }

    /** A YouTube channel's name as an artist: its automatic artist channels are called "Artist - Topic". */
    static String artistFrom(String authorName) {
        String artist = clean(authorName);
        return artist == null ? null : clean(artist.replaceFirst("\\s+-\\s+Topic$", ""));
    }

    static String artwork(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = URI.create(url);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            boolean allowed = "https".equals(uri.getScheme())
                    && ARTWORK_HOST_SUFFIXES.stream().anyMatch(suffix -> host.endsWith(suffix));
            return allowed && url.length() <= 1024 ? url : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // "https://cdn.example.com/music/My%20Song.mp3" -> "My Song"
    static String titleFromFile(String url) {
        String path;
        try {
            path = URI.create(url).getRawPath();
        } catch (IllegalArgumentException e) {
            return null; // not reached from a resolved link, which is a valid URI
        }
        String name = path == null ? "" : path.substring(path.lastIndexOf('/') + 1);
        String decoded;
        try {
            decoded = URLDecoder.decode(name, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            decoded = name;
        }
        // "%0A" and the like decode to control characters: never part of a title
        return clean(PlaybackService.titleOr(null, decoded));
    }

    /**
     * Characters never shown in a song's details: control characters, and the invisible ones that
     * change the direction of the text around them (they can make a title display as something
     * else than it is).
     */
    static final Pattern UNSAFE_CHARACTERS = Pattern.compile("[\\p{Cntrl}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]");

    static String clean(String text) {
        if (text == null) {
            return null;
        }
        // No control characters, collapsed spaces, and a sensible length
        String cleaned = UNSAFE_CHARACTERS.matcher(text).replaceAll(" ").replaceAll("\\s+", " ").trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        return cleaned.length() > MAX_TEXT_LENGTH ? cleaned.substring(0, MAX_TEXT_LENGTH) : cleaned;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
