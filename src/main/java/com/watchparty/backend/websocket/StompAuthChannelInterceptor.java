package com.watchparty.backend.websocket;

import com.watchparty.backend.model.Room;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.security.JwtService;
import com.watchparty.backend.security.UserPrincipal;

import org.springframework.http.HttpHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Secures STOMP traffic. A connection belongs to exactly one room:
 * <ul>
 *   <li>CONNECT must carry {@code Authorization: Bearer <jwt>} (user or guest) and {@code room: <code>},
 *       and the caller must already have joined that room (REST {@code POST /api/rooms/{code}/join}).</li>
 *   <li>SUBSCRIBE is allowed to that room's topics ({@code /topic/rooms/<code>...}), to that room's
 *       request/reply destinations ({@code /app/rooms/<code>/...}) and to the caller's private
 *       queues ({@code /user/queue/...}).</li>
 *   <li>SEND is allowed only to {@code /app/rooms/<code>/...}, so every message goes through the
 *       server's handlers and nobody can publish straight to a topic.</li>
 * </ul>
 * A rejected frame makes the server reply with a STOMP ERROR frame and close the connection.
 */
@Component
public class StompAuthChannelInterceptor implements ChannelInterceptor {

    public static final String ROOM_HEADER = "room";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String APP_ROOM_PREFIX = "/app/rooms/";
    private static final String USER_QUEUE_PREFIX = "/user/queue/";

    private final JwtService jwtService;
    private final RoomRepository roomRepository;

    public StompAuthChannelInterceptor(JwtService jwtService, RoomRepository roomRepository) {
        this.jwtService = jwtService;
        this.roomRepository = roomRepository;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null || accessor.getCommand() == null) {
            return message;
        }

        switch (accessor.getCommand()) {
            // STOMP is the other name a client may use for CONNECT: the same check
            case CONNECT, STOMP -> authenticate(accessor);
            case SUBSCRIBE -> authorizeSubscribe(accessor);
            case SEND -> authorizeSend(accessor);
            default -> { /* DISCONNECT, UNSUBSCRIBE, ACK... need no checks */ }
        }
        return message;
    }

    private void authenticate(StompHeaderAccessor accessor) {
        UserPrincipal principal = Optional.ofNullable(accessor.getFirstNativeHeader(HttpHeaders.AUTHORIZATION))
                .filter(header -> header.startsWith(BEARER_PREFIX))
                .flatMap(header -> jwtService.parsePrincipal(header.substring(BEARER_PREFIX.length())))
                .orElseThrow(() -> new AccessDeniedException("Missing or invalid token"));

        String code = RoomCode.normalize(accessor.getFirstNativeHeader(ROOM_HEADER))
                .orElseThrow(() -> new AccessDeniedException("Missing or invalid room code"));

        Room room = roomRepository.findByCode(code)
                .orElseThrow(() -> new AccessDeniedException("Room not found"));

        if (!roomRepository.isParticipant(code, principal.id())) {
            throw new AccessDeniedException("Join the room before connecting");
        }

        new RoomConnection(
                code,
                principal.id(),
                principal.displayName(),
                room.hostId().equals(principal.id()),
                room.canControlPlayback(principal.id()),
                room.type()
        ).storeIn(accessor.getSessionAttributes());

        accessor.setUser(principal.toAuthentication());
    }

    private static void authorizeSubscribe(StompHeaderAccessor accessor) {
        String roomCode = roomCodeOf(accessor);
        String destination = accessor.getDestination();

        boolean allowed = destination != null
                && (destination.startsWith(USER_QUEUE_PREFIX)
                || isWithin(destination, RoomEventPublisher.ROOM_TOPIC_PREFIX + roomCode)
                || isWithin(destination, APP_ROOM_PREFIX + roomCode));
        if (!allowed) {
            throw new AccessDeniedException("Not allowed to subscribe to " + destination);
        }
    }

    private static void authorizeSend(StompHeaderAccessor accessor) {
        String destination = accessor.getDestination();

        if (destination == null || !isWithin(destination, APP_ROOM_PREFIX + roomCodeOf(accessor))) {
            throw new AccessDeniedException("Not allowed to send to " + destination);
        }
    }

    private static String roomCodeOf(StompHeaderAccessor accessor) {
        return RoomConnection.from(accessor.getSessionAttributes())
                .map(RoomConnection::roomCode)
                .orElseThrow(() -> new AccessDeniedException("Not connected to a room"));
    }

    // "/topic/rooms/ABC234" covers itself and "/topic/rooms/ABC234/...", but not "/topic/rooms/ABC2345"
    private static boolean isWithin(String destination, String base) {
        return destination.equals(base) || destination.startsWith(base + "/");
    }
}
