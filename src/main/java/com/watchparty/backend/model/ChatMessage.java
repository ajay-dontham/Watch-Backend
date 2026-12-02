package com.watchparty.backend.model;

import java.util.UUID;

/**
 * A chat message in a room. Stored in Redis as JSON.
 *
 * @param sentAt server epoch milliseconds
 */
public record ChatMessage(
        UUID id,
        UUID senderId,
        String senderName,
        String text,
        long sentAt
) {
}
