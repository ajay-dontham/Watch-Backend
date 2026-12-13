package com.watchparty.backend.service;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * A song's title and artist as a lyrics lookup needs them: the way songs are named on video sites
 * ("Rick Astley - Never Gonna Give You Up (Official Video)", channel "RickAstleyVEVO") cut down to
 * the song ("Never Gonna Give You Up" by "Rick Astley").
 *
 * @param artist null when not known
 */
record SongName(String title, String artist) {

    // "(Official Video)", "[Lyrics]", "(HD Remastered)", "(Official Music Video) [4K]"...
    private static final Pattern NOISE_IN_BRACKETS = Pattern.compile(
            "\\s*[(\\[][^()\\[\\]]*\\b(official|video|audio|lyrics?|visuali[sz]er|hd|hq|4k|remaster(ed)?|m/?v"
                    + "|explicit|clean version|color coded)\\b[^()\\[\\]]*[)\\]]",
            Pattern.CASE_INSENSITIVE);
    // "Song | Album" or "Song || Label"
    private static final Pattern AFTER_BAR = Pattern.compile("\\s*\\|.*$");
    private static final Pattern VEVO = Pattern.compile("(?i)\\s*vevo$");
    private static final Pattern FEATURING = Pattern.compile("(?i)[(\\[]?\\s*\\b(feat\\.?|ft\\.?|featuring)\\s.*$");
    private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern NOT_ALPHANUMERIC = Pattern.compile("[^\\p{L}\\p{N}]+");

    static SongName of(String rawTitle, String rawArtist) {
        String title = clean(rawTitle);
        String artist = rawArtist == null ? null : clean(VEVO.matcher(rawArtist.trim()).replaceAll(""));
        if (title != null) {
            title = clean(AFTER_BAR.matcher(NOISE_IN_BRACKETS.matcher(title).replaceAll("")).replaceAll(""));
        }
        if (title != null) {
            int dash = title.indexOf(" - ");
            if (dash > 0) {
                String before = title.substring(0, dash).trim();
                String after = title.substring(dash + 3).trim();
                if (artist == null) {
                    // "Artist - Song", the usual way of naming a song in a file or a video
                    artist = before;
                    title = after;
                } else if (key(before).equals(key(artist))) {
                    title = after; // "Rick Astley - Never Gonna Give You Up" by Rick Astley
                }
            }
        }
        return new SongName(clean(title), clean(artist));
    }

    /**
     * A Spotify song's title without the version Spotify names after a dash: "Bohemian Rhapsody -
     * Remastered 2011", "… - Live" and "… - Radio Edit" are all "Bohemian Rhapsody". Spotify never
     * puts an artist before a dash, so for its songs the part after " - " is never the song; elsewhere
     * "Artist - Song" is how files and videos are named (see {@link #of}). Used wherever a Spotify
     * song is looked up by its title: its lyrics, and the same song on YouTube.
     */
    static String withoutSpotifyVersion(String title) {
        if (title == null) {
            return null;
        }
        int dash = title.indexOf(" - ");
        return dash > 0 ? title.substring(0, dash).strip() : title;
    }

    /**
     * For comparing names: lower case, without accents, punctuation, spaces or featured artists,
     * so "Señorita (feat. X)" and "senorita" match, as do "RickAstley" and "Rick Astley".
     */
    static String key(String name) {
        if (name == null) {
            return "";
        }
        String withoutGuests = FEATURING.matcher(name).replaceAll("");
        String plain = COMBINING_MARKS.matcher(Normalizer.normalize(withoutGuests, Normalizer.Form.NFD)).replaceAll("");
        return NOT_ALPHANUMERIC.matcher(plain.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    /** Whether two artist names are the same artist: equal, or one lists the other ("A, B" and "A"). */
    static boolean sameArtist(String one, String other) {
        String a = key(one);
        String b = key(other);
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        return a.equals(b) || (Math.min(a.length(), b.length()) >= 3 && (a.contains(b) || b.contains(a)));
    }

    private static String clean(String text) {
        return TrackMetadataService.clean(text);
    }
}
