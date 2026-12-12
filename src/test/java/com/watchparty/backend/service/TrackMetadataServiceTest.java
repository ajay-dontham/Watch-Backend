package com.watchparty.backend.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TrackMetadataServiceTest {

    @Test
    void showsArtworkOnlyFromTheProvidersOwnImageHostsOverHttps() {
        assertThat(TrackMetadataService.artwork("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg")).isNotNull();
        assertThat(TrackMetadataService.artwork("https://image-cdn-ak.spotifycdn.com/image/ab67")).isNotNull();
        assertThat(TrackMetadataService.artwork("https://i.scdn.co/image/ab67")).isNotNull();

        assertThat(TrackMetadataService.artwork("http://i.ytimg.com/vi/x/hqdefault.jpg")).isNull();
        assertThat(TrackMetadataService.artwork("https://tracker.example.com/pixel.gif")).isNull();
        assertThat(TrackMetadataService.artwork("https://ytimg.com.evil.example/x.jpg")).isNull();
        assertThat(TrackMetadataService.artwork("javascript:alert(1)")).isNull();
        assertThat(TrackMetadataService.artwork("not a url")).isNull();
        assertThat(TrackMetadataService.artwork(null)).isNull();
    }

    @Test
    void cleansTextFromProviders() {
        assertThat(TrackMetadataService.clean("  Midnight\u0000  City\n")).isEqualTo("Midnight City");
        // Invisible characters that turn the text around ("gnos" shown as "song.exe" and the like)
        assertThat(TrackMetadataService.clean("Song‮exe.mp3⁦x⁩")).isEqualTo("Song exe.mp3 x");
        // A link's file name decodes to whatever it says: control characters are not a title's
        assertThat(TrackMetadataService.titleFromFile("https://cdn.example.com/a/Line%0Aone%00two.mp3"))
                .isEqualTo("Line one two");
        assertThat(TrackMetadataService.clean("   ")).isNull();
        assertThat(TrackMetadataService.clean("x".repeat(500))).hasSize(TrackMetadataService.MAX_TEXT_LENGTH);
    }

    @Test
    void namesADirectLinkAfterItsFile() {
        assertThat(TrackMetadataService.titleFromFile("https://cdn.example.com/a/My%20Song.mp3?x=1"))
                .isEqualTo("My Song");
        assertThat(TrackMetadataService.titleFromFile("https://cdn.example.com/a/%E0%A4%97%E0%A5%80%E0%A4%A4.flac"))
                .isEqualTo("गीत");
        assertThat(TrackMetadataService.titleFromFile("https://cdn.example.com/a/bad%zzname.ogg")).isNull();
    }
}
