package com.watchparty.backend.service;

import com.watchparty.backend.config.MusicProperties;
import com.watchparty.backend.dto.YouTubeMatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the song a Spotify link names on YouTube, where it plays in full for everyone: Spotify's
 * embedded player plays only a 30-second preview to listeners not signed in to Spotify. The link's
 * preview offers what is found, and the person adds the video they pick like any YouTube link.
 * <p>
 * Asks the YouTube Data API with the key in {@code app.music.youtube-api-key} ({@code YOUTUBE_API_KEY};
 * without one nothing is asked): one search for the song's title ({@code search.list}: music videos
 * that may be embedded, 100 of the project's 10,000 daily quota units), then one request for the
 * length and embedding permission of what it found ({@code videos.list}: 1 unit). Kept: videos that may
 * be played on other sites, from 1 to 20 minutes long (not a 30-second clip, not an hour-long loop),
 * not live, in YouTube's order, at most {@value #MAX_MATCHES}.
 * <p>
 * The quota allows about 100 searches a day for the whole server, so:
 * <ul>
 *   <li>a song is searched for once: its matches are kept in Redis ({@code music:youtube:<spotifyTrackId>})
 *       for {@code app.music.youtube-match-ttl}, and "nothing found" for 6 hours. A search that failed
 *       is not kept: the next preview tries again;</li>
 *   <li>the server makes at most {@code app.music.youtube-searches-per-day} searches in YouTube's day,
 *       which starts at midnight Pacific Time ({@code music:youtube-searches:<date>}, counted in Redis so
 *       restarts and every server process share the count);</li>
 *   <li>a 403 (the quota is used up, or the key is not allowed to search) ends the day's searches.</li>
 * </ul>
 * Only the song's title is sent, never anything about the room or its people. The key travels in the
 * request's address, which is never logged.
 */
@Service
public class YouTubeMatchService {

    private static final Logger log = LoggerFactory.getLogger(YouTubeMatchService.class);

    static final int MAX_MATCHES = 3;
    /** Asked of the search: a few more than offered, as some turn out too short, too long or not embeddable. */
    static final int SEARCH_RESULTS = 5;
    static final Duration SHORTEST = Duration.ofMinutes(1);
    static final Duration LONGEST = Duration.ofMinutes(20);
    static final Duration NOTHING_FOUND_TTL = Duration.ofHours(6);
    /** YouTube's quota day: from midnight to midnight Pacific Time. */
    static final ZoneId QUOTA_DAY = ZoneId.of("America/Los_Angeles");
    // A day's count outlives its day, whichever time zone the server runs in
    private static final Duration COUNTER_TTL = Duration.ofDays(2);
    private static final String API = "https://www.googleapis.com/youtube/v3";
    private static final String MUSIC_CATEGORY = "10";
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern SPOTIFY_ID = Pattern.compile("[A-Za-z0-9]{22}");
    // The entities YouTube writes in titles: &amp; &lt; &gt; &quot; and numbered ones (&#39;, &#x2019;)
    private static final Pattern ENTITY = Pattern.compile("&(amp|lt|gt|quot|#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6});");
    // YouTube's reason for a refusal ("quotaExceeded"), logged only when it is a plain word
    private static final Pattern REASON = Pattern.compile("[A-Za-z]{1,64}");

    // KEYS: the day's counter | ARGV: ttlSeconds
    // Counts one more search. Returns the day's count
    private static final RedisScript<Long> COUNT_SEARCH = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
              redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private final YouTubeClient client;
    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;
    private final MusicProperties properties;
    private final Clock clock;

    /** @param clock the server's clock, unless a {@link Clock} bean says otherwise (a test's) */
    @Autowired
    public YouTubeMatchService(YouTubeClient client, StringRedisTemplate redis, JsonMapper jsonMapper,
                               MusicProperties properties, ObjectProvider<Clock> clock) {
        this(client, redis, jsonMapper, properties, clock.getIfAvailable(Clock::systemUTC));
    }

    YouTubeMatchService(YouTubeClient client, StringRedisTemplate redis, JsonMapper jsonMapper,
                        MusicProperties properties, Clock clock) {
        this.client = client;
        this.redis = redis;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Up to {@value #MAX_MATCHES} YouTube videos of a Spotify song, best first. Empty when the server
     * has no YouTube key, when nothing suitable was found, when the day's searches are used up, or when
     * YouTube could not be asked: the Spotify link is then offered as it is.
     *
     * @param spotifyTrackId the song's Spotify id (22 letters and digits)
     * @param spotifyTitle   its title as Spotify gives it ("Bohemian Rhapsody - Remastered 2011")
     */
    public List<YouTubeMatch> forSpotifySong(String spotifyTrackId, String spotifyTitle) {
        if (!properties.findsSpotifySongsOnYouTube()
                || spotifyTrackId == null || !SPOTIFY_ID.matcher(spotifyTrackId).matches()) {
            return List.of();
        }
        String query = TrackMetadataService.clean(SongName.withoutSpotifyVersion(spotifyTitle));
        if (query == null) {
            return List.of();
        }
        String key = "music:youtube:" + spotifyTrackId;
        String stored = redis.opsForValue().get(key);
        if (stored != null) {
            try {
                return List.of(jsonMapper.readValue(stored, YouTubeMatch[].class));
            } catch (RuntimeException e) {
                log.debug("Kept YouTube matches could not be read: searching again", e);
            }
        }
        if (!countSearch()) {
            return List.of();
        }
        Optional<List<YouTubeMatch>> found = search(query);
        if (found.isEmpty()) {
            return List.of(); // not kept: the next preview asks again
        }
        List<YouTubeMatch> matches = found.get();
        redis.opsForValue().set(key, jsonMapper.writeValueAsString(matches),
                matches.isEmpty() ? NOTHING_FOUND_TTL : properties.youtubeMatchTtl());
        return matches;
    }

    /** Counts one more search of today's; false when the day's are used up (nothing is asked then). */
    private boolean countSearch() {
        Long count = redis.execute(COUNT_SEARCH, List.of(searchCounter()), String.valueOf(COUNTER_TTL.toSeconds()));
        if (count != null && count <= properties.youtubeSearchesPerDay()) {
            return true;
        }
        log.debug("Today's {} YouTube searches are used up", properties.youtubeSearchesPerDay());
        return false;
    }

    private String searchCounter() {
        return "music:youtube-searches:" + LocalDate.ofInstant(clock.instant(), QUOTA_DAY);
    }

    /**
     * The videos YouTube has of a song, filtered as the class comment says. Empty when YouTube could not
     * be asked or its answer not read (as opposed to an empty list: nothing suitable was found).
     */
    private Optional<List<YouTubeMatch>> search(String query) {
        Optional<JsonNode> results = items(URI.create(API + "/search?part=snippet&type=video"
                + "&videoCategoryId=" + MUSIC_CATEGORY + "&videoEmbeddable=true&maxResults=" + SEARCH_RESULTS
                + "&q=" + encode(query) + "&key=" + encode(properties.youtubeApiKey())));
        if (results.isEmpty()) {
            return Optional.empty();
        }
        // By id, in YouTube's order
        Map<String, Candidate> candidates = new LinkedHashMap<>();
        for (JsonNode item : results.get()) {
            String id = text(item.path("id"), "videoId");
            JsonNode snippet = item.path("snippet");
            String title = TrackMetadataService.clean(unescapeHtml(text(snippet, "title")));
            // Live streams and premieres have no end, and no length to check
            boolean recorded = "none".equals(text(snippet, "liveBroadcastContent"));
            if (id != null && VIDEO_ID.matcher(id).matches() && title != null && recorded) {
                candidates.putIfAbsent(id, new Candidate(title,
                        TrackMetadataService.artistFrom(unescapeHtml(text(snippet, "channelTitle")))));
            }
        }
        if (candidates.isEmpty()) {
            return Optional.of(List.of());
        }
        // The ids were checked above: letters, digits, '-' and '_' only
        Optional<JsonNode> details = items(URI.create(API + "/videos?part=contentDetails,status&id="
                + String.join(",", candidates.keySet()) + "&key=" + encode(properties.youtubeApiKey())));
        if (details.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Duration> playable = new HashMap<>();
        for (JsonNode video : details.get()) {
            String id = text(video, "id");
            Duration length = duration(text(video.path("contentDetails"), "duration"));
            JsonNode embeddable = video.path("status").path("embeddable");
            if (id != null && length != null && embeddable.isBoolean() && embeddable.booleanValue()
                    && length.compareTo(SHORTEST) >= 0 && length.compareTo(LONGEST) <= 0) {
                playable.put(id, length);
            }
        }
        List<YouTubeMatch> matches = new ArrayList<>();
        candidates.forEach((id, candidate) -> {
            if (playable.containsKey(id) && matches.size() < MAX_MATCHES) {
                matches.add(YouTubeMatch.of(id, candidate.title(), candidate.channel(), playable.get(id).toMillis()));
            }
        });
        return Optional.of(List.copyOf(matches));
    }

    /** A video the search found, before its length and embedding permission are known. */
    private record Candidate(String title, String channel) {
    }

    /**
     * The {@code items} of a 200 answer. Empty for anything else: YouTube not reached, another status,
     * an answer that is not what the API documents. A 403 also ends today's searches.
     */
    private Optional<JsonNode> items(URI uri) {
        Optional<YouTubeClient.Answer> answer = client.get(uri);
        if (answer.isEmpty()) {
            return Optional.empty();
        }
        int status = answer.get().status();
        if (status == 403) {
            endTodaysSearches(answer.get().body());
            return Optional.empty();
        }
        if (status != 200) {
            log.debug("YouTube answered {}", status);
            return Optional.empty();
        }
        try {
            JsonNode items = jsonMapper.readTree(answer.get().body()).path("items");
            return items.isArray() ? Optional.of(items) : Optional.empty();
        } catch (RuntimeException e) {
            log.debug("YouTube's answer could not be read", e);
            return Optional.empty();
        }
    }

    /**
     * YouTube refuses with 403 when the project's quota for the day is used up, or when the key may not
     * use the API: either way no search would succeed before the quota starts again, so none is made.
     * One warning, without the key, for whoever runs the server.
     */
    private void endTodaysSearches(String body) {
        redis.opsForValue().set(searchCounter(), String.valueOf(properties.youtubeSearchesPerDay()), COUNTER_TTL);
        log.warn("YouTube refused a request (403, {}): its daily quota is used up, or the API key may not search. "
                + "Spotify songs are not looked up on YouTube again until midnight Pacific Time.", reason(body));
    }

    // {"error": {"errors": [{"reason": "quotaExceeded", ...}], ...}}
    private String reason(String body) {
        try {
            String reason = text(jsonMapper.readTree(body).path("error").path("errors").path(0), "reason");
            return reason != null && REASON.matcher(reason).matches() ? reason : "no reason given";
        } catch (RuntimeException e) {
            return "no reason given";
        }
    }

    /**
     * YouTube's titles are HTML-escaped ("Guns N&#39; Roses", "R&amp;B"): back to the text they stand
     * for. In one pass, so "&amp;lt;" becomes "&lt;", as it was written; a number that is not a
     * character stays as it is.
     */
    static String unescapeHtml(String text) {
        if (text == null || text.indexOf('&') < 0) {
            return text;
        }
        return ENTITY.matcher(text).replaceAll(entity -> Matcher.quoteReplacement(character(entity.group(1))));
    }

    private static String character(String entity) {
        return switch (entity) {
            case "amp" -> "&";
            case "lt" -> "<";
            case "gt" -> ">";
            case "quot" -> "\"";
            default -> {
                boolean hex = entity.charAt(1) == 'x' || entity.charAt(1) == 'X';
                int codePoint = Integer.parseInt(entity.substring(hex ? 2 : 1), hex ? 16 : 10);
                boolean character = Character.isValidCodePoint(codePoint)
                        && Character.getType(codePoint) != Character.SURROGATE;
                yield character ? Character.toString(codePoint) : "&" + entity + ";";
            }
        };
    }

    /** "PT3M33S" (ISO 8601, as YouTube gives lengths); null when it is not one. */
    private static Duration duration(String text) {
        if (text == null) {
            return null;
        }
        try {
            return Duration.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isString() && !value.stringValue().isBlank() ? value.stringValue() : null;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
