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
 */
@Validated
@ConfigurationProperties(prefix = "app.music")
public record MusicProperties(
        @DefaultValue("100") @Min(1) @Max(1000) int maxQueueSize,
        @DefaultValue("4s") Duration metadataTimeout,
        @DefaultValue("24h") Duration metadataCacheTtl,
        @DefaultValue("524288000") @Min(1) long maxUploadBytes,
        @DefaultValue("2147483648") @Min(1) long maxRoomBytes
) {
}
