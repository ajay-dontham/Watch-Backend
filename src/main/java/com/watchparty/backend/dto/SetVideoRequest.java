package com.watchparty.backend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param url   a direct video URL or a YouTube link; the type is detected automatically
 * @param title optional label shown to the room; without one the server finds the video's own
 */
public record SetVideoRequest(

        @NotBlank(message = "Video URL is required")
        @Size(max = 2048, message = "Video URL is too long")
        String url,

        @Size(max = 200, message = "Title cannot exceed 200 characters")
        String title
) {
}
