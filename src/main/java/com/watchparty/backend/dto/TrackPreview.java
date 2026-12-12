package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.watchparty.backend.model.TrackProvider;

/**
 * What a pasted link is, before it is added: the song, where it comes from, and whether it can be
 * played here (and why not, when it cannot).
 *
 * @param url    the canonical link (also what an "open in ..." button should open)
 * @param reason when {@code playable} is false: why, in words for the person
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TrackPreview(
        TrackProvider provider,
        String url,
        boolean playable,
        String reason,
        String title,
        String artist,
        String artworkUrl
) {
}
