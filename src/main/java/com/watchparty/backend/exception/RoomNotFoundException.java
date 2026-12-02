package com.watchparty.backend.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The room does not exist (or the code is malformed). Becomes a 404 response. */
public class RoomNotFoundException extends ResponseStatusException {

    public RoomNotFoundException() {
        super(HttpStatus.NOT_FOUND, "Room not found");
    }
}
