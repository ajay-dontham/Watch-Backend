package com.watchparty.backend.service;

import com.watchparty.backend.dto.LyricsResponse.Line;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads timed lyrics in LRC format, the common one (LRCLIB's {@code syncedLyrics}):
 * <pre>
 * [ar:Artist]               information about the song: skipped
 * [offset:+250]             every time 250 ms earlier (a negative value: later)
 * [00:12.34]A line          sung from 12.34 s
 * [00:20.00][01:15.00]Again the same line at two moments
 * [00:31.00]                a moment without words
 * [00:40.00]&lt;00:40.00&gt;Word &lt;00:40.50&gt;by word   word timings are removed, the line kept
 * </pre>
 * Anything else is skipped. The lines come out in time order.
 */
final class LrcParser {

    static final int MAX_LINES = 2_000;
    static final int MAX_LINE_LENGTH = 300;
    /** A line sung more often than this is cut there: real songs repeat a line a handful of times. */
    static final int MAX_TIMES_PER_LINE = 50;

    // [mm:ss], [mm:ss.x], [mm:ss.xx], [mm:ss.xxx], also with ':' before the fraction
    private static final Pattern TIME_TAG = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern OFFSET_TAG = Pattern.compile("^\\[offset:\\s*([+-]?\\d{1,7})\\s*]$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WORD_TAG = Pattern.compile("<\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?>");

    private LrcParser() {
    }

    /** The timed lines of {@code lrc}; empty when it has none. */
    static List<Line> parse(String lrc) {
        if (lrc == null || lrc.isBlank()) {
            return List.of();
        }
        String[] rows = lrc.split("\\r\\n|\\r|\\n");
        long offsetMs = 0;
        for (String row : rows) {
            Matcher offset = OFFSET_TAG.matcher(row.trim());
            if (offset.matches()) {
                offsetMs = Long.parseLong(offset.group(1));
            }
        }

        List<Line> lines = new ArrayList<>();
        for (String row : rows) {
            // The time tags at the start of the line, read in place: a line of a great many tags
            // (crowd-sourced data) costs time in proportion to its length, not its square
            List<Long> times = new ArrayList<>();
            Matcher tag = TIME_TAG.matcher(row);
            int at = skipSpaces(row, 0);
            while (times.size() < MAX_TIMES_PER_LINE && tag.region(at, row.length()).lookingAt()) {
                times.add(timeMs(tag));
                at = skipSpaces(row, tag.end());
            }
            if (times.isEmpty()) {
                continue; // information, or not LRC
            }
            String text = clean(WORD_TAG.matcher(row.substring(at)).replaceAll(""));
            for (long time : times) {
                if (lines.size() == MAX_LINES) {
                    break;
                }
                lines.add(new Line(Math.max(time - offsetMs, 0), text));
            }
        }
        lines.sort(Comparator.comparingLong(Line::timeMs)); // stable: lines at the same moment keep their order
        return List.copyOf(lines);
    }

    private static int skipSpaces(String text, int from) {
        int at = from;
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
            at++;
        }
        return at;
    }

    private static long timeMs(Matcher tag) {
        long minutes = Long.parseLong(tag.group(1));
        long seconds = Long.parseLong(tag.group(2));
        String fraction = tag.group(3);
        long millis = 0;
        if (fraction != null) {
            // ".5" is 500 ms, ".05" 50 ms, ".005" 5 ms
            millis = Long.parseLong(fraction) * switch (fraction.length()) {
                case 1 -> 100;
                case 2 -> 10;
                default -> 1;
            };
        }
        return (minutes * 60 + seconds) * 1000 + millis;
    }

    static String clean(String text) {
        String cleaned = TrackMetadataService.UNSAFE_CHARACTERS.matcher(text).replaceAll(" ")
                .replaceAll("\\s+", " ").trim();
        return cleaned.length() > MAX_LINE_LENGTH ? cleaned.substring(0, MAX_LINE_LENGTH) : cleaned;
    }
}
