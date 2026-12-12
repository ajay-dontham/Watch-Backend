package com.watchparty.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class MusicUploadServiceTest {

    @Test
    void keepsANameToShowNeverAPath() {
        assertThat(MusicUploadService.cleanFilename("C:\\Music\\My Song.flac")).isEqualTo("My Song.flac");
        assertThat(MusicUploadService.cleanFilename("/home/me/../../etc/passwd.mp3")).isEqualTo("passwd.mp3");
        assertThat(MusicUploadService.cleanFilename("bad" + (char) 0 + "name" + (char) 10 + ".mp3"))
                .isEqualTo("badname.mp3");
        assertThat(MusicUploadService.cleanFilename("   ")).isEqualTo("audio");
        String longName = "a".repeat(400) + ".flac";
        assertThat(MusicUploadService.cleanFilename(longName)).hasSize(255).endsWith(".flac");
    }

    @Test
    void worksOutAFilesSha256ByReadingItInPieces(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("abc.bin");
        Files.write(file, "abc".getBytes(StandardCharsets.US_ASCII));

        // The SHA-256 of "abc" (FIPS 180-2 test vector)
        assertThat(MusicUploadService.sha256Hex(file))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void readsTheSha256OfAContentDigestHeader() {
        String abc = "sha-256=:ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=:";
        assertThat(ChunkedUploadService.sha256Of(abc)).hasSize(32);
        assertThat(ChunkedUploadService.sha256Of("sha-512=:AAAA:, " + abc)).hasSize(32);
        assertThat(ChunkedUploadService.sha256Of("sha-512=:AAAA:")).isNull(); // nothing this server checks
        assertThat(ChunkedUploadService.sha256Of(null)).isNull();
    }
}
