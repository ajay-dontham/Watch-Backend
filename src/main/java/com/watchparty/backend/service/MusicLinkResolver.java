package com.watchparty.backend.service;

import com.watchparty.backend.model.TrackProvider;
import com.watchparty.backend.model.VideoSource;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a link someone pasted into a song this app knows how to play, or into a message saying
 * why not. Pure parsing: nothing is fetched here, and only links whose provider and id are
 * recognised get any further (see {@link TrackMetadataService} for the only network calls, made
 * to fixed, official endpoints).
 * <ul>
 *   <li>YouTube and YouTube Music: any form of video link (the id is checked by {@link VideoSource}).</li>
 *   <li>Spotify: a single track, as an {@code open.spotify.com/track/...} link or a {@code spotify:track:...} URI.</li>
 *   <li>A direct link to an audio file over https (mp3, m4a, aac, wav, flac, ogg, oga, opus).</li>
 *   <li>JioSaavn and Apple Music: recognised, and answered with why they cannot be played.</li>
 * </ul>
 */
public final class MusicLinkResolver {

    /**
     * A recognised link. {@code url} is canonical (one form per song, whatever was pasted).
     *
     * @param unplayableReason why the song cannot be played here; null when it can
     */
    public record MusicLink(TrackProvider provider, String url, String providerId, String unplayableReason) {

        public boolean playable() {
            return unplayableReason == null;
        }
    }

    static final int MAX_URL_LENGTH = 2048;

    static final String NOT_A_LINK = "That is not a link. Paste the address of a song.";
    static final String UNSUPPORTED = "That link is not a song this room can play. Paste a YouTube, YouTube Music "
            + "or Spotify song, or a link to an audio file (MP3, M4A, AAC, WAV, FLAC, OGG or Opus).";
    static final String JIOSAAVN_REASON = "JioSaavn songs can't be played here: JioSaavn does not let other sites "
            + "play its music.";
    static final String APPLE_REASON = "Apple Music songs can't be played here: Apple's player needs a paid "
            + "developer membership and an Apple Music subscription.";

    private static final Pattern SPOTIFY_ID = Pattern.compile("[A-Za-z0-9]{22}");
    private static final Pattern SPOTIFY_URI = Pattern.compile("spotify:track:([A-Za-z0-9]{22})");
    private static final Pattern SPOTIFY_LOCALE = Pattern.compile("intl-[a-z]{2}(-[a-z]{2})?");
    private static final Set<String> SPOTIFY_HOSTS = Set.of("open.spotify.com", "play.spotify.com");
    private static final Set<String> SPOTIFY_COLLECTIONS = Set.of("album", "playlist", "artist", "show", "episode",
            "user", "collection");
    private static final Set<String> SPOTIFY_SHORT_HOSTS = Set.of("spotify.link", "spotify.app.link");
    private static final Set<String> JIOSAAVN_HOSTS = Set.of("jiosaavn.com", "www.jiosaavn.com", "saavn.com",
            "www.saavn.com");
    private static final Set<String> APPLE_HOSTS = Set.of("music.apple.com", "itunes.apple.com");
    private static final Set<String> AUDIO_EXTENSIONS = Set.of("mp3", "m4a", "aac", "wav", "flac", "ogg", "oga",
            "opus");

    private MusicLinkResolver() {
    }

    /**
     * @throws IllegalArgumentException with a message for the person, if the link is not one this
     *                                  app recognises
     */
    public static MusicLink resolve(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Paste the link of a song");
        }
        String text = raw.trim();
        if (text.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("That link is too long");
        }
        Matcher spotifyUri = SPOTIFY_URI.matcher(text);
        if (spotifyUri.matches()) {
            return spotify(spotifyUri.group(1));
        }

        URI uri;
        try {
            uri = new URI(text);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(NOT_A_LINK);
        }
        String scheme = lower(uri.getScheme());
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw new IllegalArgumentException("A song link starts with https://");
        }
        // A link with a user name or password in it is not something to hand to every listener's browser
        if (uri.getHost() == null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(NOT_A_LINK);
        }
        String host = lower(uri.getHost()).replaceFirst("\\.$", "");

        if (VideoSource.isYouTubeHost(host)) {
            return youTube(text, host);
        }
        if (SPOTIFY_HOSTS.contains(host)) {
            return spotify(spotifyTrackId(uri));
        }
        if (SPOTIFY_SHORT_HOSTS.contains(host)) {
            throw new IllegalArgumentException("Open that short link first, then copy the full open.spotify.com "
                    + "link of the song");
        }
        if (JIOSAAVN_HOSTS.contains(host)) {
            return new MusicLink(TrackProvider.JIOSAAVN, uri.toString(), null, JIOSAAVN_REASON);
        }
        if (APPLE_HOSTS.contains(host)) {
            return new MusicLink(TrackProvider.APPLE_MUSIC, uri.toString(), null, APPLE_REASON);
        }
        if (AUDIO_EXTENSIONS.contains(extensionOf(uri.getPath()))) {
            if (!scheme.equals("https")) {
                throw new IllegalArgumentException("Use the https:// address of the file: browsers block plain "
                        + "http sound on a secure site");
            }
            return new MusicLink(TrackProvider.DIRECT_URL, uri.toString(), null, null);
        }
        throw new IllegalArgumentException(UNSUPPORTED);
    }

    private static MusicLink youTube(String text, String host) {
        VideoSource video;
        try {
            video = VideoSource.fromUrl(text, null);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("That YouTube link does not point to a song or video");
        }
        if (host.equals("music.youtube.com")) {
            return new MusicLink(TrackProvider.YOUTUBE_MUSIC, "https://music.youtube.com/watch?v=" + video.videoId(),
                    video.videoId(), null);
        }
        return new MusicLink(TrackProvider.YOUTUBE, video.url(), video.videoId(), null);
    }

    private static MusicLink spotify(String trackId) {
        return new MusicLink(TrackProvider.SPOTIFY, "https://open.spotify.com/track/" + trackId, trackId, null);
    }

    // /track/<id>, /intl-de/track/<id>, /embed/track/<id>; anything else is not a single song
    private static String spotifyTrackId(URI uri) {
        List<String> segments = Arrays.stream((uri.getPath() == null ? "" : uri.getPath()).split("/"))
                .filter(segment -> !segment.isEmpty())
                .toList();
        int at = 0;
        while (at < segments.size()
                && (SPOTIFY_LOCALE.matcher(segments.get(at)).matches() || segments.get(at).equals("embed"))) {
            at++;
        }
        String kind = at < segments.size() ? segments.get(at) : "";
        if (SPOTIFY_COLLECTIONS.contains(kind)) {
            throw new IllegalArgumentException("Paste the link of a single Spotify song, not an album, a playlist "
                    + "or a podcast");
        }
        if (!kind.equals("track") || at + 1 >= segments.size() || !SPOTIFY_ID.matcher(segments.get(at + 1)).matches()) {
            throw new IllegalArgumentException("That Spotify link does not point to a song");
        }
        return segments.get(at + 1);
    }

    private static String extensionOf(String path) {
        if (path == null) {
            return "";
        }
        String name = path.substring(path.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
