package com.watchparty.backend.dto;

import java.util.UUID;

public record GuestLoginResponse(
        String accessToken,
        String tokenType,
        long expiresIn,
        UUID guestId,
        String displayName
) {
}
