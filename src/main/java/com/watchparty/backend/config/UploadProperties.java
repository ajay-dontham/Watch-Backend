package com.watchparty.backend.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.nio.file.Path;

/**
 * @param dir folder where uploaded videos are kept while their room is open. The maximum file size
 *            is set with {@code spring.servlet.multipart.max-file-size} and here ({@code app.upload.max-file-bytes})
 * @param maxFileBytes             the largest video that can be uploaded, in bytes (2 GB by default)
 * @param chunkSize                the size of the chunks a large upload is split into (8 MB by default)
 * @param maxChunkSize             the largest chunk size we ever split a file into
 * @param maxConcurrentUploads     how many uploads one user may have in progress at the same time
 * @param maxConcurrentChunksPerUpload how many chunks of the same upload may be arriving at once
 */
@Validated
@ConfigurationProperties(prefix = "app.upload")
public record UploadProperties(
        @DefaultValue("data/uploads") Path dir,
        @DefaultValue("2147483648") @Min(1) long maxFileBytes,
        @DefaultValue("8388608") @Min(262144) long chunkSize,
        @DefaultValue("67108864") @Min(262144) long maxChunkSize,
        @DefaultValue("3") @Min(1) @Max(16) int maxConcurrentUploads,
        @DefaultValue("4") @Min(1) @Max(16) int maxConcurrentChunksPerUpload
) {
}
