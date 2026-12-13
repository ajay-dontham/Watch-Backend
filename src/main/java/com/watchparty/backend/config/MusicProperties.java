package com.watchparty.backend.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * @param maxQueueSize     the most songs a music room's queue holds
 * @param metadataTimeout  how long a provider's metadata endpoint (oEmbed) may take to answer
 * @param metadataCacheTtl how long a song's metadata is remembered (and a song that does not exist)
 * @param maxUploadBytes   the largest audio file that can be uploaded (500 MB by default: a long
 *                         lossless track fits)
 * @param maxRoomBytes     the most a music room's uploaded songs may take up together (2 GB by
 *                         default), so one room cannot fill the disk every room shares
 * @param youtubeApiKey    a YouTube Data API key, to find a Spotify song on YouTube (where it plays
 *                         in full for everyone); empty: Spotify links are offered as they are
 * @param youtubeSearchesPerDay the most YouTube searches the server makes in a day (YouTube allows a
 *                         project 100, counted from midnight Pacific Time)
 * @param youtubeMatchTtl  how long a Spotify song's YouTube matches are remembered
 */
@Validated
@ConfigurationProperties(prefix = "app.music")
public record MusicProperties(
        @DefaultValue("100") @Min(1) @Max(1000) int maxQueueSize,
        @DefaultValue("4s") Duration metadataTimeout,
        @DefaultValue("24h") Duration metadataCacheTtl,
        @DefaultValue("524288000") @Min(1) long maxUploadBytes,
        @DefaultValue("2147483648") @Min(1) long maxRoomBytes,
        @DefaultValue("") String youtubeApiKey,
        @DefaultValue("90") @Min(0) @Max(10_000) int youtubeSearchesPerDay,
        @DefaultValue("7d") Duration youtubeMatchTtl
) {

    /** Whether Spotify songs are looked up on YouTube: only with a key. */
    public boolean findsSpotifySongsOnYouTube() {
        return youtubeApiKey != null && !youtubeApiKey.isBlank() && youtubeSearchesPerDay > 0;
    }
}
