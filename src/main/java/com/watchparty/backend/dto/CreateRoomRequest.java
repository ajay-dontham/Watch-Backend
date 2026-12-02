package com.watchparty.backend.dto;

import com.watchparty.backend.model.PlaybackControl;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param playbackControl optional; EVERYONE (default) lets all members control playback, HOST_ONLY only the host
 */
public record CreateRoomRequest(

        @NotBlank(message = "Room name is required")
        @Size(max = 100, message = "Room name cannot exceed 100 characters")
        String name,

        PlaybackControl playbackControl
) {
}
