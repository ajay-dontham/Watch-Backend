package com.watchparty.backend.dto;

import java.util.UUID;

public record RegisterResponse(
        String message,
        UUID userId
) {
}
