package com.watchparty.backend.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The video a room is watching. For links and YouTube videos the server only stores and synchronizes
 * this reference: it never downloads, proxies or re-encodes the video, so every viewer plays the
 * original stream straight from its source. Uploaded files are served back exactly as uploaded.
 *
 * @param url     DIRECT_URL and YOUTUBE: the full video URL. UPLOAD: a path on this backend
 *                ({@code /api/rooms/{code}/video/file/{id}}), to be prefixed with the API's base URL
 * @param videoId YouTube video id (YOUTUBE only)
 * @param title   chosen by whoever picked the video; for a link chosen without one, the video's own
 *                (YouTube's title, or the file's name: see PlaybackService), and none if neither says anything
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record VideoSource(VideoSourceType type, String url, String videoId, String title) {

    private static final int MAX_URL_LENGTH = 2048;
    private static final Pattern YOUTUBE_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final String YOUTUBE_SHORT_HOST = "youtu.be";
    private static final Set<String> YOUTUBE_HOSTS = Set.of(
            "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com",
            "youtube-nocookie.com", "www.youtube-nocookie.com");
    private static final Set<String> YOUTUBE_ID_PATH_PREFIXES = Set.of("embed", "shorts", "live", "v");

    /**
     * Builds a source from a link pasted by a user, detecting YouTube links automatically.
     *
     * @throws IllegalArgumentException with a user-facing message if the link cannot be used
     */
    public static VideoSource fromUrl(String rawUrl, String rawTitle) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("Video URL is required");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("Video URL is too long");
        }

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("That is not a valid URL");
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw new IllegalArgumentException("Video URL must start with http:// or https://");
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("That is not a valid URL");
        }

        String title = rawTitle == null || rawTitle.isBlank() ? null : rawTitle.trim();
        String host = uri.getHost().toLowerCase(Locale.ROOT);

        if (isYouTubeHost(host)) {
            String videoId = youTubeVideoId(uri, host);
            // One canonical URL per video, whatever form of link was pasted
            return new VideoSource(VideoSourceType.YOUTUBE, "https://www.youtube.com/watch?v=" + videoId, videoId, title);
        }
        return new VideoSource(VideoSourceType.DIRECT_URL, uri.toString(), null, title);
    }

    /** Whether a (lower-case) host name is YouTube's, YouTube Music's included. */
    public static boolean isYouTubeHost(String host) {
        return host.equals(YOUTUBE_SHORT_HOST) || YOUTUBE_HOSTS.contains(host);
    }

    private static String youTubeVideoId(URI uri, String host) {
        String[] segments = uri.getPath() == null ? new String[0] : uri.getPath().replaceFirst("^/+", "").split("/");
        String candidate = null;

        if (host.equals(YOUTUBE_SHORT_HOST)) {
            candidate = segments.length > 0 ? segments[0] : null;                    // youtu.be/<id>
        } else if (segments.length > 0 && segments[0].equals("watch")) {
            candidate = queryParameter(uri, "v");                                    // /watch?v=<id>
        } else if (segments.length > 1 && YOUTUBE_ID_PATH_PREFIXES.contains(segments[0])) {
            candidate = segments[1];                                                 // /embed/<id>, /shorts/<id>...
        }

        if (candidate == null || !YOUTUBE_ID.matcher(candidate).matches()) {
            throw new IllegalArgumentException("That YouTube link does not point to a video");
        }
        return candidate;
    }

    private static String queryParameter(URI uri, String name) {
        if (uri.getRawQuery() == null) {
            return null;
        }
        String prefix = name + "=";
        for (String pair : uri.getRawQuery().split("&")) {
            if (pair.startsWith(prefix)) {
                return pair.substring(prefix.length());
            }
        }
        return null;
    }
}
