package com.watchparty.backend.exception;

import com.watchparty.backend.model.RoomType;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;

import java.util.Locale;

/**
 * Someone tried to enter a room as the other type (a music room from a video room's address, or
 * the reverse). Becomes a 409 problem detail that names the room's real type, so a client can send
 * them to the right place:
 * <pre>
 * { "status": 409, "detail": "...", "code": "ROOM_TYPE_MISMATCH", "roomType": "MUSIC" }
 * </pre>
 */
public class RoomTypeMismatchException extends ErrorResponseException {

    public static final String CODE = "ROOM_TYPE_MISMATCH";

    public RoomTypeMismatchException(RoomType actual) {
        super(HttpStatus.CONFLICT, problem(actual), null);
    }

    private static ProblemDetail problem(RoomType actual) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT,
                "This code belongs to a " + actual.name().toLowerCase(Locale.ROOT) + " room");
        problem.setProperty("code", CODE);
        problem.setProperty("roomType", actual.name());
        return problem;
    }
}
