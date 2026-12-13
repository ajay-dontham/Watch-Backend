package com.watchparty.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class SongNameTest {

    @ParameterizedTest
    @CsvSource(delimiter = ';', nullValues = "-", value = {
            // title as the song came; artist as it came; title for the lookup; artist for the lookup
            "Never Gonna Give You Up; Rick Astley; Never Gonna Give You Up; Rick Astley",
            // The channel "RickAstleyVEVO" is the artist "RickAstley": "Rick Astley", once compared
            "Rick Astley - Never Gonna Give You Up (Official Video); RickAstleyVEVO; Never Gonna Give You Up; RickAstley",
            "Rick Astley - Never Gonna Give You Up (Official Music Video) [4K]; Rick Astley; Never Gonna Give You Up; Rick Astley",
            "Midnight City [Lyrics]; M83; Midnight City; M83",
            "Blinding Lights (Official Audio) | After Hours; The Weeknd; Blinding Lights; The Weeknd",
            "Bohemian Rhapsody (Remastered 2011); Queen; Bohemian Rhapsody; Queen",
            // A file or a video named "Artist - Song", with no artist known
            "Daft Punk - Get Lucky; -; Get Lucky; Daft Punk",
            // Words that only look like noise stay: a live recording is another recording
            "Hotel California (Live); Eagles; Hotel California (Live); Eagles",
            "Holiday recording; -; Holiday recording; -",
    })
    void cutsAVideoTitleDownToTheSong(String title, String artist, String expectedTitle, String expectedArtist) {
        assertThat(SongName.of(title, artist)).isEqualTo(new SongName(expectedTitle, expectedArtist));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            // As Spotify names versions: after a dash, never an artist before one
            "Bohemian Rhapsody - Remastered 2011; Bohemian Rhapsody",
            "Hey Jude - Remastered 2015; Hey Jude",
            "Hotel California - 2013 Remaster - Live; Hotel California",
            "Blinding Lights; Blinding Lights",
            // A hyphen inside a word, or a dash with nothing before it, is no version
            "Ob-La-Di, Ob-La-Da; Ob-La-Di, Ob-La-Da",
            "- Live; - Live",
    })
    void aSpotifySongsTitleLosesTheVersionAfterTheDash(String title, String expected) {
        assertThat(SongName.withoutSpotifyVersion(title)).isEqualTo(expected);
    }

    @Test
    void aSpotifySongWithoutATitleHasNone() {
        assertThat(SongName.withoutSpotifyVersion(null)).isNull();
    }

    @Test
    void namesAreComparedWithoutCaseAccentsPunctuationOrGuests() {
        assertThat(SongName.key("Señorita (feat. Somebody)")).isEqualTo(SongName.key("senorita"));
        assertThat(SongName.key("Don't Stop Me Now")).isEqualTo(SongName.key("dont stop me now"));
        assertThat(SongName.key("Get Lucky ft. Pharrell")).isEqualTo("getlucky");
        assertThat(SongName.key(null)).isEmpty();
    }

    @Test
    void artistsMatchWhenOneListsTheOther() {
        assertThat(SongName.sameArtist("Rick Astley", "RickAstley")).isTrue();
        assertThat(SongName.sameArtist("Calvin Harris, Dua Lipa", "Calvin Harris")).isTrue();
        assertThat(SongName.sameArtist("Queen", "Queen Latifah")).isTrue(); // a known looseness: the title must match too
        assertThat(SongName.sameArtist("M83", "Muse")).isFalse();
        assertThat(SongName.sameArtist("U2", "U2")).isTrue();
        assertThat(SongName.sameArtist("U2", "U23 Band")).isFalse(); // too short to be found inside another name
        assertThat(SongName.sameArtist(null, "Muse")).isFalse();
    }
}
