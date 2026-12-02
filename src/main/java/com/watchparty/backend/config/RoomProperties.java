package com.watchparty.backend.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * @param ttl                    safety net: a room is deleted from Redis after this long without activity
 *                               (joins, host connections; kept alive while the host is connected)
 * @param maxParticipants        maximum people in a room, host included
 * @param hostGracePeriod        how long a room survives without its host connected over WebSocket:
 *                               after the host's last connection drops, or after creation if the host never connects
 * @param participantGracePeriod how long someone other than the host keeps their place in a room without
 *                               being connected over WebSocket: after their last connection drops, or after
 *                               joining if they never connect. Then they are removed, as if they had left
 * @param chatHistorySize        how many recent chat messages a room keeps for people who join later
 */
@Validated
@ConfigurationProperties(prefix = "app.room")
public record RoomProperties(
        @DefaultValue("12h") Duration ttl,
        @DefaultValue("4") @Min(2) @Max(500) int maxParticipants,
        @DefaultValue("30s") Duration hostGracePeriod,
        @DefaultValue("2m") Duration participantGracePeriod,
        @DefaultValue("100") @Min(1) @Max(1000) int chatHistorySize
) {
}
