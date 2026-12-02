package com.watchparty.backend.dto;

/**
 * Clock synchronization, so clients can convert server timestamps to their own clock.
 * The client sends its current time and gets it back with the server's time:
 * <pre>
 * roundTrip = clientNow - clientTime
 * offset    = serverTime - (clientTime + roundTrip / 2)     // serverNow ≈ clientNow + offset
 * </pre>
 * Taking a few samples and keeping the one with the smallest round trip gives the best estimate.
 */
public final class TimeSync {

    private TimeSync() {
    }

    public record Request(long clientTime) {
    }

    public record Response(long clientTime, long serverTime) {
    }
}
