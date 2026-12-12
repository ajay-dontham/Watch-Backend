package com.watchparty.backend.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class AudioFileFormatTest {

    /** Text followed by raw bytes: {@code bytes("ID3", 4, 0)}. */
    private static byte[] bytes(String text, int... more) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
        for (int value : more) {
            out.write(value);
        }
        return out.toByteArray();
    }

    private static byte[] raw(int... values) {
        return bytes("", values);
    }

    static Stream<Arguments> realStarts() {
        return Stream.of(
                arguments("song.mp3", bytes("ID3", 4, 0, 0, 0, 0, 0, 0), AudioFileFormat.MP3),
                // An MP3 without a tag starts with a frame: 0xFFFB is MPEG-1 Layer III
                arguments("song.MP3", raw(0xFF, 0xFB, 0x90, 0x64), AudioFileFormat.MP3),
                arguments("song.m4a", concat(raw(0, 0, 0, 0x20), bytes("ftypM4A ")), AudioFileFormat.M4A),
                arguments("song.aac", raw(0xFF, 0xF1, 0x50, 0x80), AudioFileFormat.AAC),
                arguments("song.wav", concat(bytes("RIFF", 0x24, 0, 0, 0), bytes("WAVE")), AudioFileFormat.WAV),
                arguments("song.flac", bytes("fLaC", 0, 0, 0, 0x22), AudioFileFormat.FLAC),
                arguments("song.ogg", bytes("OggS", 0, 2), AudioFileFormat.OGG),
                arguments("song.oga", bytes("OggS", 0, 2), AudioFileFormat.OGA),
                arguments("song.opus", bytes("OggS", 0, 2), AudioFileFormat.OPUS));
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] both = new byte[first.length + second.length];
        System.arraycopy(first, 0, both, 0, first.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    @ParameterizedTest
    @MethodSource("realStarts")
    void recognisesEachFormatByItsNameAndItsFirstBytes(String name, byte[] header, AudioFileFormat format) {
        assertThat(AudioFileFormat.detect(name, header)).hasValue(format);
    }

    @Test
    void refusesAFileWhoseBytesAreNotWhatItsNameSays() {
        assertThat(AudioFileFormat.detect("song.mp3", bytes("<!doctype html>"))).isEmpty();
        assertThat(AudioFileFormat.detect("song.flac", concat(bytes("RIFF", 0, 0, 0, 0), bytes("WAVE")))).isEmpty();
        assertThat(AudioFileFormat.detect("song.wav", concat(bytes("RIFF", 0, 0, 0, 0), bytes("AVI ")))).isEmpty();
        // 0xFFF1 is AAC (layer 0), not an MP3 frame
        assertThat(AudioFileFormat.detect("song.mp3", raw(0xFF, 0xF1, 0x50, 0x80))).isEmpty();
        assertThat(AudioFileFormat.detect("song.mp4", concat(raw(0, 0, 0, 0x20), bytes("ftypisom")))).isEmpty();
        assertThat(AudioFileFormat.detect(null, new byte[12])).isEmpty();
        assertThat(AudioFileFormat.detect("song.mp3", new byte[0])).isEmpty();
    }

    @Test
    void knowsTheExtensionsAndWhatEachIsServedAs() {
        assertThat(AudioFileFormat.hasKnownExtension("Track 01.FLAC")).isTrue();
        assertThat(AudioFileFormat.hasKnownExtension("video.mkv")).isFalse();
        assertThat(AudioFileFormat.hasKnownExtension("no extension")).isFalse();
        assertThat(AudioFileFormat.fromExtension("opus")).hasValue(AudioFileFormat.OPUS);
        assertThat(AudioFileFormat.MP3.contentType()).isEqualTo("audio/mpeg");
        assertThat(AudioFileFormat.FLAC.contentType()).isEqualTo("audio/flac");
    }
}
