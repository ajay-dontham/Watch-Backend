package com.watchparty.backend.dto;

import com.watchparty.backend.model.PlaybackControl;
import com.watchparty.backend.model.RoomType;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param playbackControl optional; EVERYONE (default) lets all members control playback, HOST_ONLY only the host
 * @param type            optional; VIDEO (default) for a watch party, MUSIC for a music party
 * @param queueControl    optional, MUSIC rooms only: EVERYONE lets all members add songs, HOST_ONLY only
 *                        the host. Not given: the same as {@code playbackControl}. Ignored for VIDEO rooms
 */
public record CreateRoomRequest(

        @NotBlank(message = "Room name is required")
        @Size(max = 100, message = "Room name cannot exceed 100 characters")
        String name,

        PlaybackControl playbackControl,

        RoomType type,

        PlaybackControl queueControl
) {

    public CreateRoomRequest(String name, PlaybackControl playbackControl, RoomType type) {
        this(name, playbackControl, type, null);
    }
}
