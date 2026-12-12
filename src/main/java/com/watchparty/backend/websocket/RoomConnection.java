package com.watchparty.backend.websocket;

import com.watchparty.backend.model.RoomType;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What a WebSocket session is connected to and may do, decided once when the STOMP CONNECT frame is
 * authenticated and kept in the session attributes. Room settings never change after creation, so
 * message handlers can trust this without asking Redis again.
 *
 * @param roomType VIDEO or MUSIC: which kind of playback messages the room accepts
 */
public record RoomConnection(
        String roomCode,
        UUID userId,
        String displayName,
        boolean host,
        boolean canControlPlayback,
        RoomType roomType
) {

    static final String SESSION_ATTRIBUTE = RoomConnection.class.getName();

    public static Optional<RoomConnection> from(Map<String, Object> sessionAttributes) {
        return sessionAttributes != null && sessionAttributes.get(SESSION_ATTRIBUTE) instanceof RoomConnection connection
                ? Optional.of(connection)
                : Optional.empty();
    }

    void storeIn(Map<String, Object> sessionAttributes) {
        sessionAttributes.put(SESSION_ATTRIBUTE, this);
    }
}
