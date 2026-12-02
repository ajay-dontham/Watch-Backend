package com.watchparty.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.file.Path;

/**
 * @param dir folder where uploaded videos are kept while their room is open. The maximum file size
 *            is set with {@code spring.servlet.multipart.max-file-size}.
 */
@ConfigurationProperties(prefix = "app.upload")
public record UploadProperties(
        @DefaultValue("data/uploads") Path dir
) {
}
