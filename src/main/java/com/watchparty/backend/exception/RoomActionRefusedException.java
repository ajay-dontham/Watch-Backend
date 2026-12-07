package com.watchparty.backend.exception;

/**
 * Something a room member asked for over the WebSocket that cannot be done right now, with a
 * message written for that person (it is sent to them as it is). Other exceptions are answered
 * with a generic message, so internal details never reach a client.
 */
public class RoomActionRefusedException extends RuntimeException {

    public RoomActionRefusedException(String message) {
        super(message);
    }
}
