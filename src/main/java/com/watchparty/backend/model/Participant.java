package com.watchparty.backend.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A person in a room: a registered user or a guest. Stored in Redis as JSON.
 */
public record Participant(
        UUID id,
        String displayName,
        boolean guest,
        Instant joinedAt
) {
}
