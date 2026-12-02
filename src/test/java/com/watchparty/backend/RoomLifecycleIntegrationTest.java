package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.stomp.StompSession;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.BlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of the host-controlled room lifecycle over real WebSocket (STOMP) connections.
 * Needs the local PostgreSQL and Redis; uses Redis database 15.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.room.host-grace-period=2s",
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=15"
})
class RoomLifecycleIntegrationTest extends AbstractRoomIntegrationTest {

    private static final Duration GRACE = Duration.ofSeconds(2);

    @Test
    void hostReconnectingWithinGracePeriodKeepsTheRoom() throws Exception {
        String host = guestToken("Host");
        String member = guestToken("Member");
        String code = createRoom(host);
        joinRoom(member, code);

        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(member, code), code);
        StompSession hostSession = connect(host, code);
        awaitEvent(events, "HOST_ONLINE");

        hostSession.disconnect();
        Map<String, Object> offline = awaitEvent(events, "HOST_OFFLINE");
        assertThat(offline.get("hostGraceDeadline")).isNotNull();

        connect(host, code);
        awaitEvent(events, "HOST_ONLINE");

        // Well past the grace period: the room must still exist
        assertNoEvent(events, "ROOM_CLOSED", GRACE.plusSeconds(2));
        assertThat(roomStatus(member, code)).isEqualTo(HttpStatus.OK);

        // Host leaving explicitly closes the room for everyone straight away
        leaveRoom(host, code);
        assertThat(awaitEvent(events, "ROOM_CLOSED").get("reason")).isEqualTo("HOST_LEFT");
        assertThat(roomStatus(member, code)).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void roomIsClosedAndMembersRemovedWhenHostDoesNotReconnect() throws Exception {
        String host = guestToken("Host");
        String member = guestToken("Member");
        String code = createRoom(host);
        joinRoom(member, code);

        StompSession memberSession = connect(member, code);
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(memberSession, code);
        StompSession hostSession = connect(host, code);
        awaitEvent(events, "HOST_ONLINE");

        hostSession.disconnect();
        Instant deadline = Instant.parse((String) awaitEvent(events, "HOST_OFFLINE").get("hostGraceDeadline"));

        Map<String, Object> closed = awaitEvent(events, "ROOM_CLOSED");
        assertThat(closed.get("reason")).isEqualTo("HOST_TIMEOUT");
        assertThat(Instant.parse((String) closed.get("timestamp"))).isAfterOrEqualTo(deadline);

        assertThat(roomStatus(member, code)).isEqualTo(HttpStatus.NOT_FOUND);
        awaitDisconnected(memberSession); // the server closed the member's socket
    }

    @Test
    void roomIsClosedWhenHostNeverConnects() throws Exception {
        String host = guestToken("Host");
        String member = guestToken("Member");
        String code = createRoom(host);
        joinRoom(member, code);

        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(member, code), code);

        assertThat(awaitEvent(events, "ROOM_CLOSED").get("reason")).isEqualTo("HOST_TIMEOUT");
        assertThat(roomStatus(member, code)).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void hostWithTwoConnectionsStaysOnlineUntilTheLastOneCloses() throws Exception {
        String host = guestToken("Host");
        String member = guestToken("Member");
        String code = createRoom(host);
        joinRoom(member, code);

        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(member, code), code);
        StompSession firstTab = connect(host, code);
        awaitEvent(events, "HOST_ONLINE");
        StompSession secondTab = connect(host, code);

        firstTab.disconnect();
        assertNoEvent(events, "HOST_OFFLINE", Duration.ofSeconds(1));

        secondTab.disconnect();
        awaitEvent(events, "HOST_OFFLINE");
        awaitEvent(events, "ROOM_CLOSED");
    }

    @Test
    void participantEventsAreBroadcast() throws Exception {
        String host = guestToken("Host");
        String member = guestToken("Member");
        String code = createRoom(host);

        BlockingQueue<Map<String, Object>> hostEvents = subscribeRoomEvents(connect(host, code), code);

        joinRoom(member, code);
        Map<String, Object> joined = awaitEvent(hostEvents, "PARTICIPANT_JOINED");
        @SuppressWarnings("unchecked")
        Map<String, Object> participant = (Map<String, Object>) joined.get("participant");
        assertThat(participant.get("displayName")).isEqualTo("Member");

        StompSession memberSession = connect(member, code);
        leaveRoom(member, code);
        awaitEvent(hostEvents, "PARTICIPANT_LEFT");
        awaitDisconnected(memberSession);

        leaveRoom(host, code);
    }

    @Test
    void connectionsAreAuthenticatedAndLimitedToTheirOwnRoom() throws Exception {
        String host = guestToken("Host");
        String outsider = guestToken("Outsider");
        String code = createRoom(host);
        String otherCode = createRoom(guestToken("Other host"));

        assertThat(canConnect(null, code)).as("no token").isFalse();
        assertThat(canConnect("not-a-jwt", code)).as("invalid token").isFalse();
        assertThat(canConnect(outsider, code)).as("not a member of the room").isFalse();
        assertThat(canConnect(host, "ZZZZZZ")).as("unknown room").isFalse();

        StompSession hostSession = connect(host, code);
        subscribeRoomEvents(hostSession, otherCode);
        awaitDisconnected(hostSession); // subscribing to another room's topic is rejected

        leaveRoom(host, code);
    }

    private boolean canConnect(String token, String code) {
        try {
            StompSession session = connect(token, code);
            Thread.sleep(300);
            return session.isConnected();
        } catch (Exception e) {
            return false;
        }
    }
}
