package com.watchparty.backend.service;

import com.watchparty.backend.config.LyricsProperties;
import com.watchparty.backend.config.RoomProperties;
import com.watchparty.backend.dto.LyricsResponse;
import com.watchparty.backend.dto.LyricsResponse.Line;
import com.watchparty.backend.exception.RoomNotFoundException;
import com.watchparty.backend.model.MusicTrack;
import com.watchparty.backend.model.Room;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.RoomType;
import com.watchparty.backend.model.TrackProvider;
import com.watchparty.backend.repository.MusicRepository;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.service.LyricsProvider.Query;
import com.watchparty.backend.service.LyricsProvider.Result;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * The lyrics of a song in a music room's queue, for anyone in the room, from the
 * {@link LyricsProvider} (LRCLIB). Only the song's title, artist, album and length are sent to the
 * provider, never anything about the room or the people in it.
 * <p>
 * A song's answer is kept with its room ({@code room:{CODE}:lyrics}, one field per song, expiring
 * like the room): asked for once per song, whatever length or how often listeners ask, and gone
 * with the room, so what Redis holds stays bounded by the rooms that exist. A provider that could
 * not be asked is not kept. A search by another name is the listener's own and is never kept.
 * When many listeners open the lyrics of a song at once, the provider is asked once.
 */
@Service
public class LyricsService {

    private static final Logger log = LoggerFactory.getLogger(LyricsService.class);

    static final int MAX_PLAIN_LENGTH = 20_000;
    static final int MAX_TIMED_TEXT = 20_000;
    /** LRCLIB matches lengths from 1 second to an hour. */
    static final long LONGEST_SONG_MS = 3_600_000;

    private final RoomRepository roomRepository;
    private final MusicRepository musicRepository;
    private final LyricsProvider provider;
    private final StringRedisTemplate redis;
    private final JsonMapper jsonMapper;
    private final LyricsProperties properties;
    private final RoomProperties roomProperties;
    private final ConcurrentMap<String, CompletableFuture<LyricsResponse>> inFlight = new ConcurrentHashMap<>();

    public LyricsService(RoomRepository roomRepository, MusicRepository musicRepository, LyricsProvider provider,
                         StringRedisTemplate redis, JsonMapper jsonMapper, LyricsProperties properties,
                         RoomProperties roomProperties) {
        this.roomRepository = roomRepository;
        this.musicRepository = musicRepository;
        this.provider = provider;
        this.redis = redis;
        this.jsonMapper = jsonMapper;
        this.properties = properties;
        this.roomProperties = roomProperties;
    }

    /**
     * What the listener may say about the song, to find its lyrics: the length their player measured
     * (used when the song itself does not say), or another title or artist to search for (when the
     * song's own did not find any). Any of them may be null.
     */
    public record Hints(Long durationMs, String title, String artist) {

        public static final Hints NONE = new Hints(null, null, null);
    }

    /**
     * The lyrics of song {@code trackId} in the room's queue. The caller must be in the room.
     * 404 when the song is not in the queue; 409 in a video room.
     */
    public LyricsResponse lyricsFor(UserPrincipal user, String rawCode, UUID trackId, Hints hints) {
        String code = RoomCode.normalize(rawCode).orElseThrow(RoomNotFoundException::new);
        Room room = roomRepository.findByCode(code).orElseThrow(RoomNotFoundException::new);
        if (!roomRepository.isParticipant(code, user.id())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Join the room first");
        }
        if (room.type() != RoomType.MUSIC) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, MusicService.VIDEO_ROOM);
        }
        MusicTrack track = musicRepository.find(code).state().queue().stream()
                .filter(song -> song.id().equals(trackId))
                .findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "That song is not in this room's queue"));
        if (!properties.enabled()) {
            return LyricsResponse.of(LyricsResponse.Status.NOT_FOUND);
        }
        Hints given = hints == null ? Hints.NONE : hints;
        Query query = queryFor(track, given);
        if (query.title() == null) {
            return LyricsResponse.of(LyricsResponse.Status.NOT_FOUND);
        }
        if (isSearch(given)) {
            // A search by another name is this listener's own: asked for, never kept
            return lookUp("search:" + code + ":" + trackId + ":" + lower(query.title()) + "|" + lower(query.artist()),
                    query);
        }
        // The song's own lyrics: kept with the room, for this song, whatever length later askers send
        String key = RoomCache.lyrics(code);
        String stored = (String) redis.opsForHash().get(key, trackId.toString());
        if (stored != null) {
            return jsonMapper.readValue(stored, LyricsResponse.class);
        }
        LyricsResponse answer = lookUp("song:" + code + ":" + trackId, query);
        if (answer.status() != LyricsResponse.Status.UNAVAILABLE) {
            redis.opsForHash().put(key, trackId.toString(), jsonMapper.writeValueAsString(answer));
            redis.expire(key, roomProperties.ttl());
        }
        return answer;
    }

    private static boolean isSearch(Hints hints) {
        return TrackMetadataService.clean(hints.title()) != null || TrackMetadataService.clean(hints.artist()) != null;
    }

    /** Where a music room's lyrics are kept: a key of the room's, which expires like the room. */
    static final class RoomCache {
        private RoomCache() {
        }

        static String lyrics(String code) {
            return "room:{" + code + "}:lyrics";
        }
    }

    static Query queryFor(MusicTrack track, Hints hints) {
        String title = TrackMetadataService.clean(hints.title());
        String artist = TrackMetadataService.clean(hints.artist());
        boolean searching = title != null || artist != null;
        // A song's own length first. Spotify's player may only know a 30-second preview's
        Long lengthMs = track.durationMs() != null ? track.durationMs()
                : track.source() != null && track.source().provider() == TrackProvider.SPOTIFY ? null
                : hints.durationMs();
        Integer seconds = lengthMs != null && lengthMs >= 1_000 && lengthMs <= LONGEST_SONG_MS
                ? Math.toIntExact(Math.round(lengthMs / 1000.0))
                : null;
        return new Query(
                title != null ? title : songTitle(track),
                searching ? artist : track.artist(),
                searching ? null : track.album(),
                seconds);
    }

    /**
     * The title to look a song up by. Spotify names versions after a dash ("Bohemian Rhapsody -
     * Remastered 2011", "… - Live", "… - Radio Edit"), never an artist before one, so for its songs
     * the part after " - " goes; elsewhere "Artist - Song" is how files and videos are named.
     */
    private static String songTitle(MusicTrack track) {
        String title = track.title();
        if (title != null && track.source() != null && track.source().provider() == TrackProvider.SPOTIFY) {
            int dash = title.indexOf(" - ");
            if (dash > 0) {
                return title.substring(0, dash).strip();
            }
        }
        return title;
    }

    /**
     * Asks the provider, once for everyone asking the same thing at the same moment: the others wait
     * for that answer, but never longer than a lookup may take. Any failure is "unavailable": the
     * listener may try again.
     */
    private LyricsResponse lookUp(String key, Query query) {
        CompletableFuture<LyricsResponse> mine = new CompletableFuture<>();
        CompletableFuture<LyricsResponse> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return running.get(longestLookup().toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return LyricsResponse.of(LyricsResponse.Status.UNAVAILABLE);
            } catch (ExecutionException | TimeoutException e) {
                return LyricsResponse.of(LyricsResponse.Status.UNAVAILABLE);
            }
        }
        LyricsResponse answer;
        try {
            answer = responseOf(provider.find(query));
        } catch (RuntimeException e) {
            log.warn("Lyrics could not be looked up", e);
            answer = LyricsResponse.of(LyricsResponse.Status.UNAVAILABLE);
        } finally {
            inFlight.remove(key, mine);
        }
        mine.complete(answer);
        return answer;
    }

    /** A lookup asks the provider up to three times, each within the timeout. */
    private Duration longestLookup() {
        return properties.timeout().multipliedBy(3).plusSeconds(1);
    }

    /**
     * Timed lyrics when the provider's times fit this recording; otherwise the words alone (from the
     * plain lyrics, or from the timed ones without their times): never shown as if timed.
     */
    LyricsResponse responseOf(Result result) {
        String artist = TrackMetadataService.clean(result.matchedArtist());
        return switch (result.status()) {
            case INSTRUMENTAL ->
                    new LyricsResponse(LyricsResponse.Status.INSTRUMENTAL, null, null, provider.name(), artist);
            case NOT_FOUND -> LyricsResponse.of(LyricsResponse.Status.NOT_FOUND);
            case UNAVAILABLE -> LyricsResponse.of(LyricsResponse.Status.UNAVAILABLE);
            case FOUND -> {
                List<Line> lines = withinLimit(LrcParser.parse(result.syncedLrc()));
                if (result.timedForThisRecording() && !lines.isEmpty()) {
                    yield new LyricsResponse(LyricsResponse.Status.SYNCED, lines, null, provider.name(), artist);
                }
                String plain = plain(result.plain());
                if (plain == null && !lines.isEmpty()) {
                    plain = plain(lines.stream().map(Line::text).filter(text -> !text.isEmpty())
                            .collect(Collectors.joining("\n")));
                }
                yield plain == null
                        ? LyricsResponse.of(LyricsResponse.Status.NOT_FOUND)
                        : new LyricsResponse(LyricsResponse.Status.PLAIN, null, plain, provider.name(), artist);
            }
        };
    }

    static String plain(String text) {
        if (text == null) {
            return null;
        }
        // Line breaks kept, any other control character removed
        String cleaned = text.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[\\p{Cntrl}&&[^\n]]", " ")
                .replaceAll("[\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]", "")
                .replaceAll("\n{3,}", "\n\n")
                .strip();
        if (cleaned.isEmpty()) {
            return null;
        }
        return cleaned.length() > MAX_PLAIN_LENGTH ? cleaned.substring(0, MAX_PLAIN_LENGTH) : cleaned;
    }

    /** Timed lines up to {@link #MAX_TIMED_TEXT} characters of words: more than any song has. */
    static List<Line> withinLimit(List<Line> lines) {
        int total = 0;
        for (int i = 0; i < lines.size(); i++) {
            total += lines.get(i).text().length();
            if (total > MAX_TIMED_TEXT) {
                return List.copyOf(lines.subList(0, i));
            }
        }
        return lines;
    }

    private static String lower(String text) {
        return text == null ? "" : text.toLowerCase(Locale.ROOT);
    }
}
