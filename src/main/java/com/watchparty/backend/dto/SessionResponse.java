package com.watchparty.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.UUID;

/**
 * Answer of {@code POST /api/auth/refresh}: a new access token and who the session belongs to,
 * which is everything a client needs to restore a signed-in state after a page reload.
 *
 * @param expiresIn lifetime of the access token in milliseconds
 * @param email     absent for guests
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SessionResponse(
        String accessToken,
        String tokenType,
        long expiresIn,
        UUID userId,
        String displayName,
        String email,
        boolean guest
) {
}
