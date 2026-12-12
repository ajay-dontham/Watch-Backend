package com.watchparty.backend.service;

import com.watchparty.backend.config.LyricsProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Lyrics from LRCLIB (https://lrclib.net), a free, crowd-sourced lyrics database with an open API
 * and no key. Its documentation (read on 12 December 2026) describes:
 * <ul>
 *   <li>{@code GET /api/get?track_name&artist_name[&album_name][&duration]}: the song with that
 *       signature, matched to within 2 seconds of {@code duration}; 404 when there is none</li>
 *   <li>{@code GET /api/search?track_name[&artist_name]}: up to 20 songs</li>
 *   <li>records with {@code trackName, artistName, albumName, duration, instrumental,
 *       plainLyrics, syncedLyrics} (LRC)</li>
 *   <li>about 45 requests a minute per address for clients that do not name themselves, and
 *       {@code 429} with {@code Retry-After}, which must be honoured</li>
 * </ul>
 * First the exact signature is asked for; if that finds nothing, a search, from which only a song
 * with the same title (and the same artist, when known) is taken. Timed lyrics count only when the
 * song's length is within 2 seconds of the recording's, as LRCLIB itself matches: lyrics timed for
 * another version of a song (a music video with an intro, a live take) would run ahead or behind,
 * so then only their words are used. A song without a known artist is taken only from a match of
 * title and length; a song known by its title alone (a Spotify link), only when one artist clearly
 * has the most songs of that title (see {@link #byTitleAlone}).
 */
@Component
public class LrclibLyricsProvider implements LyricsProvider {

    private static final Logger log = LoggerFactory.getLogger(LrclibLyricsProvider.class);
    static final String API = "https://lrclib.net/api";
    /** LRCLIB's own tolerance when it matches a length. */
    static final int LENGTH_TOLERANCE_S = 2;
    static final Duration DEFAULT_PAUSE = Duration.ofMinutes(1);
    static final Duration LONGEST_PAUSE = Duration.ofMinutes(10);
    /** A song known by its title alone: its artist needs at least this many songs of that title. */
    static final int TITLE_ONLY_MIN_SONGS = 2;
    // "A, B", "A & B", "A feat. B", "A x B", "A / B", "A; B", "A and B", "A with B"
    private static final Pattern ARTIST_SEPARATOR = Pattern.compile(
            "\\s*(?:,|&|;|/|\\s(?:x|and|with|feat\\.?|ft\\.?|featuring)\\s)\\s*", Pattern.CASE_INSENSITIVE);

    private final LrclibClient client;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final int requestsPerMinute;
    /** After a 429, LRCLIB is not asked again before this moment. */
    private volatile Instant pausedUntil = Instant.EPOCH;
    /** When the requests of the last minute were sent, oldest first. */
    private final Deque<Instant> recentRequests = new ArrayDeque<>();

    @Autowired
    public LrclibLyricsProvider(LrclibClient client, JsonMapper jsonMapper, LyricsProperties properties) {
        this(client, jsonMapper, Clock.systemUTC(), properties.maxRequestsPerMinute());
    }

    LrclibLyricsProvider(LrclibClient client, JsonMapper jsonMapper, Clock clock, int requestsPerMinute) {
        this.client = client;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.requestsPerMinute = requestsPerMinute;
    }

    /**
     * Whether another request may go to LRCLIB now: at most {@code requestsPerMinute} in any minute,
     * from the whole server, so that no listener (nor all of them together) makes LRCLIB ask this
     * server to stop.
     */
    private synchronized boolean mayAsk() {
        Instant now = Instant.now(clock);
        Instant minuteAgo = now.minus(Duration.ofMinutes(1));
        while (!recentRequests.isEmpty() && !recentRequests.peekFirst().isAfter(minuteAgo)) {
            recentRequests.pollFirst();
        }
        if (recentRequests.size() >= requestsPerMinute) {
            return false;
        }
        recentRequests.addLast(now);
        return true;
    }

    @Override
    public String name() {
        return "LRCLIB";
    }

    @Override
    public Result find(Query query) {
        SongName song = SongName.of(query.title(), query.artist());
        if (song.title() == null) {
            return Result.of(Status.NOT_FOUND);
        }
        Integer length = query.durationSeconds();
        try {
            if (song.artist() == null && length == null) {
                // A Spotify link gives only a title
                return byTitleAlone(song.title());
            }
            if (song.artist() != null) {
                Optional<JsonNode> exact = ask(signatureUri(song, query.album(), length));
                if (exact.isPresent() && exact.get().isObject()) {
                    return resultOf(exact.get(), length);
                }
            }
            // Searched by title and artist; a song whose artist LRCLIB spells differently is found
            // by its title alone, and its artist compared here
            List<JsonNode> found = new ArrayList<>(records(ask(searchUri(song.title(), song.artist()))));
            Optional<JsonNode> best = best(found, song, length);
            if (best.isEmpty() && song.artist() != null) {
                best = best(records(ask(searchUri(song.title(), null))), song, length);
            }
            return best.map(record -> resultOf(record, length)).orElseGet(() -> Result.of(Status.NOT_FOUND));
        } catch (Unavailable e) {
            return Result.of(Status.UNAVAILABLE);
        }
    }

    /**
     * A song known by its title alone: whose it is, worked out from LRCLIB's songs of exactly that
     * title. Most popular songs have covers there too, so the artist is taken only when one clearly
     * has the most of them: at least {@link #TITLE_ONLY_MIN_SONGS}, at least half of all, and at
     * least twice as many as the next artist ("Never Gonna Give You Up": Rick Astley 11 of 18).
     * Otherwise nothing ("Perfect": Ed Sheeran's and Fairground Attraction's are different songs):
     * another song's lyrics would be worse than none. One search, nothing more.
     */
    private Result byTitleAlone(String title) {
        String key = SongName.key(title);
        List<JsonNode> sameTitle = records(ask(searchUri(title, null))).stream()
                .filter(record -> SongName.key(text(record, "trackName")).equals(key))
                .filter(record -> !leadArtist(text(record, "artistName")).isEmpty())
                .toList();
        Map<String, List<JsonNode>> byArtist = new LinkedHashMap<>();
        sameTitle.forEach(record -> byArtist
                .computeIfAbsent(leadArtist(text(record, "artistName")), artist -> new ArrayList<>())
                .add(record));
        List<List<JsonNode>> ranked = byArtist.values().stream()
                .sorted(Comparator.comparingInt((List<JsonNode> songs) -> songs.size()).reversed())
                .toList();
        if (ranked.isEmpty()) {
            return Result.of(Status.NOT_FOUND);
        }
        List<JsonNode> leader = ranked.get(0);
        int next = ranked.size() > 1 ? ranked.get(1).size() : 0;
        boolean clear = leader.size() >= TITLE_ONLY_MIN_SONGS
                && leader.size() * 2 >= sameTitle.size()
                && leader.size() >= next * 2;
        if (!clear) {
            return Result.of(Status.NOT_FOUND);
        }
        JsonNode chosen = typical(leader);
        return resultOf(chosen, null).matchedTo(text(chosen, "artistName"));
    }

    /**
     * Of one artist's versions of a song, the usual one: with words (timed ones first), and of the
     * length most of them have, not a live take or an extended mix.
     */
    private static JsonNode typical(List<JsonNode> versions) {
        List<JsonNode> withWords = versions.stream()
                .filter(record -> !record.path("instrumental").asBoolean(false))
                .filter(record -> text(record, "syncedLyrics") != null || text(record, "plainLyrics") != null)
                .toList();
        if (withWords.isEmpty()) {
            return versions.get(0); // an instrumental, or a song nobody wrote down
        }
        double[] lengths = withWords.stream().map(record -> record.get("duration"))
                .filter(duration -> duration != null && duration.isNumber())
                .mapToDouble(JsonNode::asDouble).sorted().toArray();
        double middle = lengths.length == 0 ? 0 : lengths[lengths.length / 2];
        return withWords.stream()
                .min(Comparator
                        .comparing((JsonNode record) -> text(record, "syncedLyrics") == null)
                        .thenComparingDouble(record -> lengths.length == 0 ? 0 : lengthDifference(record, middle)))
                .orElseThrow();
    }

    /** The first artist named ("Pritam, Arijit Singh" is Pritam's), as compared by {@link SongName#key}. */
    static String leadArtist(String artists) {
        return artists == null ? "" : SongName.key(ARTIST_SEPARATOR.split(artists.strip(), 2)[0]);
    }

    /** The song to take from a search: same title, same artist (when known), the closest length. */
    private static Optional<JsonNode> best(List<JsonNode> records, SongName song, Integer length) {
        String title = SongName.key(song.title());
        return records.stream()
                .filter(record -> SongName.key(text(record, "trackName")).equals(title))
                .filter(record -> song.artist() == null
                        ? length != null && lengthDifference(record, length) <= LENGTH_TOLERANCE_S
                        : SongName.sameArtist(text(record, "artistName"), song.artist()))
                .min(Comparator
                        .comparingDouble((JsonNode record) -> length == null ? 0 : lengthDifference(record, length))
                        .thenComparing(record -> text(record, "syncedLyrics") == null)
                        .thenComparing(record -> text(record, "plainLyrics") == null));
    }

    private static Result resultOf(JsonNode record, Integer length) {
        if (record.path("instrumental").asBoolean(false)) {
            return Result.of(Status.INSTRUMENTAL);
        }
        String synced = text(record, "syncedLyrics");
        String plain = text(record, "plainLyrics");
        if (synced == null && plain == null) {
            return Result.of(Status.NOT_FOUND);
        }
        boolean sameRecording = length == null || lengthDifference(record, length) <= LENGTH_TOLERANCE_S;
        return new Result(Status.FOUND, synced, plain, sameRecording);
    }

    private static double lengthDifference(JsonNode record, double length) {
        JsonNode duration = record.get("duration");
        return duration != null && duration.isNumber() ? Math.abs(duration.asDouble() - length) : Double.MAX_VALUE;
    }

    /** The answer's JSON for a 200, empty for a 404; {@link Unavailable} for anything else. */
    private Optional<JsonNode> ask(URI uri) {
        if (Instant.now(clock).isBefore(pausedUntil)) {
            throw new Unavailable();
        }
        if (!mayAsk()) {
            log.debug("Lyrics requests to LRCLIB are at their limit of {} a minute", requestsPerMinute);
            throw new Unavailable();
        }
        LrclibClient.Answer answer = client.get(uri).orElseThrow(Unavailable::new);
        return switch (answer.status()) {
            case 200 -> {
                try {
                    yield Optional.of(jsonMapper.readTree(answer.body()));
                } catch (RuntimeException e) {
                    log.debug("LRCLIB's answer could not be read", e);
                    throw new Unavailable();
                }
            }
            case 404 -> Optional.empty();
            case 429 -> {
                Duration pause = answer.retryAfterSeconds() == null
                        ? DEFAULT_PAUSE
                        : Duration.ofSeconds(Math.max(answer.retryAfterSeconds(), 1));
                pausedUntil = Instant.now(clock).plus(pause.compareTo(LONGEST_PAUSE) > 0 ? LONGEST_PAUSE : pause);
                log.info("LRCLIB asked to wait: lyrics are not looked up for {} s", pause.toSeconds());
                throw new Unavailable();
            }
            default -> throw new Unavailable();
        };
    }

    private static List<JsonNode> records(Optional<JsonNode> answer) {
        List<JsonNode> records = new ArrayList<>();
        answer.filter(JsonNode::isArray).ifPresent(array -> array.forEach(records::add));
        return records;
    }

    private static URI signatureUri(SongName song, String album, Integer length) {
        StringBuilder uri = new StringBuilder(API).append("/get?track_name=").append(encode(song.title()))
                .append("&artist_name=").append(encode(song.artist()));
        if (album != null && !album.isBlank()) {
            uri.append("&album_name=").append(encode(album));
        }
        if (length != null) {
            uri.append("&duration=").append(length);
        }
        return URI.create(uri.toString());
    }

    private static URI searchUri(String title, String artist) {
        StringBuilder uri = new StringBuilder(API).append("/search?track_name=").append(encode(title));
        if (artist != null) {
            uri.append("&artist_name=").append(encode(artist));
        }
        return URI.create(uri.toString());
    }

    private static String text(JsonNode record, String field) {
        JsonNode value = record.get(field);
        return value != null && value.isString() && !value.stringValue().isBlank() ? value.stringValue() : null;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** LRCLIB could not be asked, or its answer not read. */
    private static final class Unavailable extends RuntimeException {
        Unavailable() {
            super(null, null, false, false);
        }
    }
}
