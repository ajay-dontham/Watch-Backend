package com.watchparty.backend.model;

import java.util.UUID;

/**
 * Who a browser session belongs to. Stored in Redis as JSON.
 *
 * @param subjectId   the user's id, or the guest's id
 * @param displayName kept for guests, who exist nowhere else; registered users are read from the database
 */
public record Session(UUID subjectId, boolean guest, String displayName) {

    public static Session ofUser(UUID userId) {
        return new Session(userId, false, null);
    }

    public static Session ofGuest(UUID guestId, String displayName) {
        return new Session(guestId, true, displayName);
    }
}
