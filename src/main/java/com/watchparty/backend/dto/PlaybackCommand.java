package com.watchparty.backend.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * What a client's player is doing after the user pressed play, pause or seek. Clients always send the
 * full picture, so the server never has to merge partial updates and concurrent commands cannot conflict:
 * the last one received wins.
 * <ul>
 *   <li>play:  {@code {"playing": true,  "positionMs": 12000}}</li>
 *   <li>pause: {@code {"playing": false, "positionMs": 15400}}</li>
 *   <li>seek:  {@code {"playing": <unchanged>, "positionMs": 90000}}</li>
 * </ul>
 *
 * @param playbackRate optional; omitted keeps the current speed
 * @param version the client's {@code version} field of the state it last saw; a command from an older
 *                version is stale and refused, so a late play/pause/seek cannot override a newer state
 */
public record PlaybackCommand(

        @NotNull Boolean playing,

        @NotNull @PositiveOrZero Long positionMs,

        @DecimalMin("0.25") @DecimalMax("4.0") Double playbackRate,

        Long version
) {
}
