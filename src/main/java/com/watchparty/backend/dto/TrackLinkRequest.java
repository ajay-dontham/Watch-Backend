package com.watchparty.backend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param url a song link: YouTube, YouTube Music, Spotify, or a direct link to an audio file
 */
public record TrackLinkRequest(

        @NotBlank(message = "Paste the link of a song")
        @Size(max = 2048, message = "That link is too long")
        String url
) {
}
