package com.watchparty.backend;

import com.watchparty.backend.model.RoomType;
import com.watchparty.backend.repository.RoomRepository;
import com.watchparty.backend.service.RoomLifecycleService;
import com.watchparty.backend.websocket.RoomConnection;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.messaging.simp.stomp.StompSession;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of presence: who is connected to a room, what the room is told about it, and what
 * happens to someone who stays away. Over real WebSocket (STOMP) connections.
 * Needs the local PostgreSQL and Redis; uses Redis database 10.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.room.host-grace-period=4s",
        "app.room.participant-grace-period=2s",
        "app.room.max-participants=2",
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=10"
})
class RoomPresenceIntegrationTest extends AbstractRoomIntegrationTest {

    private static final Duration HOST_GRACE = Duration.ofSeconds(4);
    private static final Duration PARTICIPANT_GRACE = Duration.ofSeconds(2);

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private RoomLifecycleService lifecycleService;

    @Autowired
    private RoomRepository roomRepository;

    // ---- The host, in the room's details ----------------------------------------------------

    @Test
    void aNewRoomSaysItsHostIsNotConnectedYetAndUntilWhenTheyMustBe() {
        Instant before = Instant.now();

        Map<String, Object> room = post("/api/rooms", guestToken("Host"), Map.of("name", "Test room"));

        assertThat(room.get("hostOnline")).isEqualTo(false);
        Instant deadline = Instant.parse((String) room.get("hostGraceDeadline"));
        assertThat(deadline).isBetween(before.plus(HOST_GRACE).minusSeconds(1), Instant.now().plus(HOST_GRACE));
    }

    @Test
    void roomDetailsSayWhetherTheHostIsConnected() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(member.token(), code), code);

        StompSession hostSession = connect(host.token(), code);
        awaitEvent(events, "HOST_ONLINE");
        Map<String, Object> online = getRoom(member.token(), code);
        assertThat(online.get("hostOnline")).isEqualTo(true);
        assertThat(online).doesNotContainKey("hostGraceDeadline");

        hostSession.disconnect();
        Instant announced = Instant.parse((String) awaitEvent(events, "HOST_OFFLINE").get("hostGraceDeadline"));

        // Someone who joins or reconnects now did not get that event: the details tell them the same
        Map<String, Object> offline = getRoom(member.token(), code);
        assertThat(offline.get("hostOnline")).isEqualTo(false);
        assertThat(Instant.parse((String) offline.get("hostGraceDeadline"))).isEqualTo(announced);

        connect(host.token(), code);
        awaitEvent(events, "HOST_ONLINE");
        assertThat(getRoom(member.token(), code).get("hostOnline")).isEqualTo(true);
    }

    // ---- Everyone, in the room's details and in events --------------------------------------

    @Test
    void roomDetailsSayWhoIsConnected() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        connect(host.token(), code);

        Map<String, Object> joined = joinRoom(member.token(), code);
        assertThat(onlineOf(joined, host)).as("the host is connected").isTrue();
        assertThat(onlineOf(joined, member)).as("the member has only joined so far").isFalse();

        connect(member.token(), code);
        Thread.sleep(300);
        assertThat(onlineOf(getRoom(host.token(), code), member)).isTrue();
    }

    @Test
    void theRoomIsToldWhenSomeoneGoesOfflineAndWhenTheyAreBack() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(host.token(), code), code);
        joinRoom(member.token(), code);

        StompSession memberSession = connect(member.token(), code);
        assertThat(awaitEvent(events, "PARTICIPANT_ONLINE").get("participantId")).isEqualTo(member.id());

        memberSession.disconnect();
        assertThat(awaitEvent(events, "PARTICIPANT_OFFLINE").get("participantId")).isEqualTo(member.id());
        assertThat(onlineOf(getRoom(host.token(), code), member)).isFalse();

        connect(member.token(), code); // back within the grace period
        awaitEvent(events, "PARTICIPANT_ONLINE");

        // Well past the grace period: still in the room
        assertNoEvent(events, "PARTICIPANT_LEFT", PARTICIPANT_GRACE.plusSeconds(2));
        assertThat(roomStatus(member.token(), code)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void someoneWithTwoConnectionsIsOnlineUntilTheLastOneCloses() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(host.token(), code), code);
        joinRoom(member.token(), code);

        StompSession firstTab = connect(member.token(), code);
        awaitEvent(events, "PARTICIPANT_ONLINE");
        StompSession secondTab = connect(member.token(), code);
        assertNoEvent(events, "PARTICIPANT_ONLINE", Duration.ofMillis(700)); // they already were

        firstTab.disconnect();
        assertNoEvent(events, "PARTICIPANT_OFFLINE", Duration.ofSeconds(1));

        secondTab.disconnect();
        awaitEvent(events, "PARTICIPANT_OFFLINE");
    }

    @Test
    void theHostComingAndGoingIsAlsoAnnouncedAsAParticipant() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(member.token(), code), code);

        StompSession hostSession = connect(host.token(), code);
        assertThat(awaitEvent(events, "PARTICIPANT_ONLINE").get("participantId")).isEqualTo(host.id());

        hostSession.disconnect();
        assertThat(awaitEvent(events, "PARTICIPANT_OFFLINE").get("participantId")).isEqualTo(host.id());
    }

    // ---- Staying away -----------------------------------------------------------------------

    @Test
    void someoneWhoStaysAwayIsRemovedAndTheirPlaceIsFree() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        Guest newcomer = guest("Newcomer");
        String code = createRoom(host.token());
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(host.token(), code), code);
        joinRoom(member.token(), code);
        StompSession memberSession = connect(member.token(), code);
        awaitEvent(events, "PARTICIPANT_ONLINE");

        // The room holds two: nobody else gets in while the member has their place
        assertThat(exchange(HttpMethod.POST, "/api/rooms/" + code + "/join", newcomer.token(), null).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        memberSession.disconnect(); // closes the tab and never comes back
        Instant wentOffline = Instant.now();
        awaitEvent(events, "PARTICIPANT_OFFLINE");

        Map<String, Object> left = awaitEvent(events, "PARTICIPANT_LEFT");
        assertThat(left.get("participantId")).isEqualTo(member.id());
        assertThat(Duration.between(wentOffline, Instant.now())).isGreaterThanOrEqualTo(PARTICIPANT_GRACE.minusMillis(300));

        assertThat(participantsOf(getRoom(host.token(), code))).hasSize(1);
        assertThat(roomStatus(member.token(), code)).as("no longer a participant").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(canConnect(member.token(), code)).as("cannot connect without joining again").isFalse();

        // The place is free...
        joinRoom(newcomer.token(), code);
        assertThat(awaitEvent(events, "PARTICIPANT_JOINED")).isNotNull();
        leaveRoom(newcomer.token(), code);

        // ...and the one who was removed can join again like anyone else
        joinRoom(member.token(), code);
        assertThat(roomStatus(member.token(), code)).isEqualTo(HttpStatus.OK);
    }

    @Test
    void someoneWhoJoinsButNeverConnectsIsRemoved() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(host.token(), code), code);

        joinRoom(member.token(), code);
        awaitEvent(events, "PARTICIPANT_JOINED");

        assertThat(awaitEvent(events, "PARTICIPANT_LEFT").get("participantId")).isEqualTo(member.id());
        assertThat(participantsOf(getRoom(host.token(), code))).hasSize(1);
    }

    @Test
    void joiningAgainWhileAlreadyInTheRoomDoesNotStartTheClockAgain() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(host.token(), code), code);
        joinRoom(member.token(), code);
        connect(member.token(), code);
        awaitEvent(events, "PARTICIPANT_ONLINE");

        joinRoom(member.token(), code); // what opening the room page a second time does

        assertNoEvent(events, "PARTICIPANT_LEFT", PARTICIPANT_GRACE.plusSeconds(2));
    }

    @Test
    void theHostIsNeverRemovedForBeingAway() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(member.token(), code), code);
        StompSession hostSession = connect(host.token(), code);
        awaitEvent(events, "HOST_ONLINE");

        hostSession.disconnect();
        awaitEvent(events, "HOST_OFFLINE");

        // Past the participants' grace period, within the host's: the host still has their place
        assertNoEvent(events, "PARTICIPANT_LEFT", PARTICIPANT_GRACE.plusSeconds(1));
        assertThat(participantsOf(getRoom(member.token(), code))).hasSize(2);

        // What does happen to a host who stays away: the room closes
        assertThat(awaitEvent(events, "ROOM_CLOSED").get("reason")).isEqualTo("HOST_TIMEOUT");
    }

    @Test
    void someoneWhoLeavesIsNotRemovedASecondTimeLater() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(host.token(), code), code);
        joinRoom(member.token(), code);
        connect(member.token(), code);
        awaitEvent(events, "PARTICIPANT_ONLINE");

        leaveRoom(member.token(), code);
        awaitEvent(events, "PARTICIPANT_LEFT");

        assertNoEvent(events, "PARTICIPANT_LEFT", PARTICIPANT_GRACE.plusSeconds(2));
        assertNoEvent(events, "PARTICIPANT_OFFLINE", Duration.ofMillis(300));
    }

    // ---- After a restart --------------------------------------------------------------------

    @Test
    void connectionsOfAPreviousServerProcessAreForgottenAtStartup() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        StompSession hostSession = connect(host.token(), code);
        Thread.sleep(300);

        // What a server that stopped without closing its connections leaves behind in Redis
        redis.opsForSet().add("room:{" + code + "}:host-sessions", "session-of-a-dead-process");
        redis.opsForHash().put("room:{" + code + "}:sessions", "session-of-a-dead-process", host.id());

        hostSession.disconnect();
        Thread.sleep(500);
        assertThat(getRoom(host.token(), code).get("hostOnline"))
                .as("the dead connection makes the host look connected")
                .isEqualTo(true);

        lifecycleService.forgetConnectionsOfPreviousProcess(); // what a starting server does

        Map<String, Object> room = getRoom(host.token(), code);
        assertThat(room.get("hostOnline")).isEqualTo(false);
        assertThat(Instant.parse((String) room.get("hostGraceDeadline"))).isAfter(Instant.now());

        // The host gets the usual time to come back; this one does not
        Thread.sleep(HOST_GRACE.plusSeconds(2).toMillis());
        assertThat(roomStatus(host.token(), code)).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aHostWhoReconnectsAfterARestartKeepsTheRoom() throws Exception {
        Guest host = guest("Host");
        String code = createRoom(host.token());
        connect(host.token(), code).disconnect();
        redis.opsForSet().add("room:{" + code + "}:host-sessions", "session-of-a-dead-process");

        lifecycleService.forgetConnectionsOfPreviousProcess();
        connect(host.token(), code); // the browser reconnects by itself within seconds

        Thread.sleep(HOST_GRACE.plusSeconds(2).toMillis());
        Map<String, Object> room = getRoom(host.token(), code);
        assertThat(room.get("hostOnline")).isEqualTo(true);
    }

    // ---- Helpers ----------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> participantsOf(Map<String, Object> room) {
        return (List<Map<String, Object>>) room.get("participants");
    }

    private static boolean onlineOf(Map<String, Object> room, Guest who) {
        return participantsOf(room).stream()
                .filter(participant -> who.id().equals(participant.get("id")))
                .map(participant -> (Boolean) participant.get("online"))
                .findFirst()
                .orElseThrow(() -> new AssertionError(who + " is not in the room"));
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

    // ---- Records and connections that disagree ----------------------------------------------

    @Test
    void aConnectionRecordWhoseConnectionIsNotOpenIsForgotten() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(host.token(), code), code);
        // A record of a connection that is not open on this server (Redis failed when it closed)
        roomRepository.participantConnected(code, "lost-session", UUID.fromString(member.id()), Duration.ofHours(1));
        assertThat(roomRepository.findOnlineParticipants(code)).contains(UUID.fromString(member.id()));

        lifecycleService.reconcileConnectionRecords();

        assertThat(awaitEvent(events, "PARTICIPANT_OFFLINE")).containsEntry("participantId", member.id());
        assertThat(roomRepository.findOnlineParticipants(code)).doesNotContain(UUID.fromString(member.id()));
        // ...and, like anyone who stays away, they are removed after the grace period
        assertThat(awaitEvent(events, "PARTICIPANT_LEFT")).containsEntry("participantId", member.id());
    }

    @Test
    void aConnectionOfSomeoneWhoIsNoLongerInTheRoomIsNotRecorded() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token());
        joinRoom(member.token(), code);
        BlockingQueue<Map<String, Object>> events = subscribeRoomEvents(connect(host.token(), code), code);
        leaveRoom(member.token(), code);
        awaitEvent(events, "PARTICIPANT_LEFT");

        // Their connection passed the membership check a moment before they were removed
        UUID memberId = UUID.fromString(member.id());
        lifecycleService.connected("late-session", new RoomConnection(code, memberId, "Member", false, true, RoomType.VIDEO));

        assertNoEvent(events, "PARTICIPANT_ONLINE", Duration.ofMillis(500));
        assertThat(roomRepository.findOnlineParticipants(code)).doesNotContain(memberId);
    }

}
