package com.watchparty.backend.repository;

import java.util.List;
import java.util.UUID;

/**
 * Redis key names for rooms.
 * <pre>
 * room:{CODE}                 String  room metadata as JSON
 * room:{CODE}:participants    Hash    participantId -> participant JSON
 * room:{CODE}:sessions        Hash    open WebSocket session id -> participantId (everyone, host included)
 * room:{CODE}:host-sessions   Set     the host's open WebSocket session ids
 * room:{CODE}:playback        Hash    selected video and playback state
 * room:{CODE}:chat            List    recent chat messages as JSON, oldest first
 * room:{CODE}:music           Hash    a music room's queue and playback: "state" (JSON) and "rev",
 *                                     a revision for compare-and-set writes
 * rooms:closing               ZSet    room code -> epoch millis when it closes unless the host (re)connects
 * rooms:leaving               ZSet    "CODE:participantId" -> epoch millis when that participant is
 *                                     removed from the room unless they (re)connect
 * </pre>
 * The {CODE} hash tag keeps a room's keys in one Redis Cluster slot.
 */
final class RoomKeys {

    static final String CLOSING_INDEX = "rooms:closing";
    static final String LEAVING_INDEX = "rooms:leaving";

    private RoomKeys() {
    }

    static String room(String code) {
        return "room:{" + code + "}";
    }

    static String participants(String code) {
        return room(code) + ":participants";
    }

    static String sessions(String code) {
        return room(code) + ":sessions";
    }

    static String hostSessions(String code) {
        return room(code) + ":host-sessions";
    }

    static String playback(String code) {
        return room(code) + ":playback";
    }

    static String chat(String code) {
        return room(code) + ":chat";
    }

    static String music(String code) {
        return room(code) + ":music";
    }

    /** The entry of one participant in {@link #LEAVING_INDEX}. */
    static String leavingMember(String code, UUID participantId) {
        return code + ":" + participantId;
    }

    /** Every key that belongs to one room. */
    static List<String> allOf(String code) {
        return List.of(room(code), participants(code), sessions(code), hostSessions(code), playback(code), chat(code),
                music(code));
    }

    /**
     * KEYS for the lifecycle scripts, in the order they expect:
     * room, participants, hostSessions, closingIndex, playback, chat, sessions, music.
     */
    static List<String> lifecycle(String code) {
        return List.of(room(code), participants(code), hostSessions(code), CLOSING_INDEX, playback(code), chat(code),
                sessions(code), music(code));
    }

    /** KEYS for the presence scripts, in the order they expect: room, participants, sessions, leavingIndex. */
    static List<String> presence(String code) {
        return List.of(room(code), participants(code), sessions(code), LEAVING_INDEX);
    }
}
