package com.watchparty.backend.dto;

import java.util.UUID;

/**
 * Where a song of the queue goes: right after another song of the queue, or to the top.
 * Relative to a song, not a number, so a song added or removed by someone else at the same moment
 * cannot send it to the wrong place; and asking twice changes nothing the second time.
 *
 * @param after the song it goes after; null (or left out) for the top of the queue
 */
public record QueuePositionRequest(UUID after) {
}
