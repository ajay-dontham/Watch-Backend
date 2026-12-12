package com.watchparty.backend.service;

import com.watchparty.backend.dto.LyricsResponse.Line;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LrcParserTest {

    @Test
    void readsTimedLinesInOrder() {
        String lrc = """
                [ar:M83]
                [ti:Midnight City]
                [00:05.10]Waiting in a car
                [00:09.5]Waiting for a ride in the dark
                [01:02.345]The city is my church
                """;

        assertThat(LrcParser.parse(lrc)).containsExactly(
                new Line(5_100, "Waiting in a car"),
                new Line(9_500, "Waiting for a ride in the dark"),
                new Line(62_345, "The city is my church"));
    }

    @Test
    void aLineSungSeveralTimesAppearsAtEachMoment() {
        assertThat(LrcParser.parse("[00:20.00][01:15.00]Again\n[00:30.00]Between")).containsExactly(
                new Line(20_000, "Again"),
                new Line(30_000, "Between"),
                new Line(75_000, "Again"));
    }

    @Test
    void keepsMomentsWithoutWordsAndRemovesWordTimings() {
        assertThat(LrcParser.parse("[00:31.00]\n[00:40.00]<00:40.00>Word <00:40.50>by <00:41.00>word"))
                .containsExactly(new Line(31_000, ""), new Line(40_000, "Word by word"));
    }

    @Test
    void appliesTheOffset() {
        // A positive offset shows every line earlier; no line before the start
        assertThat(LrcParser.parse("[offset:+250]\n[00:00.10]First\n[00:10.00]Second")).containsExactly(
                new Line(0, "First"), new Line(9_750, "Second"));
        assertThat(LrcParser.parse("[offset:-500]\n[00:10.00]Later")).containsExactly(new Line(10_500, "Later"));
    }

    @Test
    void acceptsOtherSpellingsOfTimesAndLineEndings() {
        assertThat(LrcParser.parse("[1:02]Short\r\n[01:03:50]Colon\r[100:00.00]Long song")).containsExactly(
                new Line(62_000, "Short"), new Line(63_500, "Colon"), new Line(6_000_000, "Long song"));
    }

    @Test
    void skipsWhatIsNotTimedAndCleansText() {
        List<Line> lines = LrcParser.parse("Just words\n[xx:yy]Broken\n[00:01.00]  Tab\there\u0007  ");

        assertThat(lines).containsExactly(new Line(1_000, "Tab here"));
    }

    @Test
    void nothingTimedIsEmpty() {
        assertThat(LrcParser.parse(null)).isEmpty();
        assertThat(LrcParser.parse("  ")).isEmpty();
        assertThat(LrcParser.parse("Plain words only\nAnd more")).isEmpty();
    }

    @Test
    void aLineWithAGreatManyTimesTakesLinearTimeAndKeepsTheFirstFifty() {
        // About a megabyte of tags on one line: copying the rest of the line for each tag would take
        // hours; read in place it takes milliseconds
        String line = "[00:01.00]".repeat(100_000) + "Again";

        long started = System.nanoTime();
        List<Line> lines = LrcParser.parse(line);

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        assertThat(lines).hasSize(LrcParser.MAX_TIMES_PER_LINE);
        // The rest of the tags (beyond the fifty) are left in the text, cleaned
        assertThat(lines.get(0).timeMs()).isEqualTo(1_000);
    }

    @Test
    void limitsHowMuchItReads() {
        String line = "[00:01.00]" + "a".repeat(LrcParser.MAX_LINE_LENGTH + 50) + "\n";

        List<Line> lines = LrcParser.parse(line.repeat(LrcParser.MAX_LINES + 10));

        assertThat(lines).hasSize(LrcParser.MAX_LINES);
        assertThat(lines.get(0).text()).hasSize(LrcParser.MAX_LINE_LENGTH);
    }
}
