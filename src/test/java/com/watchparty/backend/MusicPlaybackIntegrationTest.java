package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.messaging.simp.stomp.StompSession;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Synchronized playback in music rooms, driven like real clients: several people connected to the
 * room's WebSocket play, pause, seek and change songs, and everyone gets the same versioned state.
 * Songs are direct audio links, which need no provider lookup. Uses Redis database 4.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=4"
})
class MusicPlaybackIntegrationTest extends AbstractRoomIntegrationTest {

    private static final String SONG_ONE = "https://cdn.example.com/music/one.mp3";
    private static final String SONG_TWO = "https://cdn.example.com/music/two.mp3";
    private static final String SONG_THREE = "https://cdn.example.com/music/three.ogg";
    private static final Duration QUIET = Duration.ofMillis(700);

    @Test
    void playPauseAndSeekReachEveryoneWithNewVersions() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);
        String first = addSong(host, code, SONG_ONE);
        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> hostUpdates = subscribeJson(hostSession, musicTopic(code));
        BlockingQueue<Map<String, Object>> memberUpdates = subscribeJson(memberSession, musicTopic(code));

        // A member plays: everyone (the member too) gets the state, stamped by the server
        long before = System.currentTimeMillis();
        memberSession.send(playbackDestination(code), playback(first, true, 12_000, 1));
        Map<String, Object> played = awaitEvent(hostUpdates, "MUSIC_PLAY");
        assertThat(played).containsEntry("actorId", member.id());
        // The queue did not change, so it is not sent again: only the playback, with the queue's version
        assertThat(played).doesNotContainKey("music").containsKey("playback");
        assertThat(music(played)).doesNotContainKey("queue").containsEntry("queueVersion", 1);
        Map<String, Object> state = music(played);
        assertThat(state).containsEntry("playing", true).containsEntry("currentTrackId", first)
                .containsEntry("updatedBy", member.id());
        assertThat(number(state, "positionMs")).isEqualTo(12_000);
        assertThat(number(state, "playbackVersion")).isEqualTo(2);
        assertThat(number(state, "queueVersion")).isEqualTo(1); // playing is not a change to the queue
        assertThat(number(state, "updatedAt")).isBetween(before, System.currentTimeMillis());
        assertThat(state).containsKey("serverTime");
        assertThat(music(awaitEvent(memberUpdates, "MUSIC_PLAY"))).containsEntry("playbackVersion", 2);

        // The host seeks while it plays, then pauses
        hostSession.send(playbackDestination(code), playback(first, true, 90_000, 2));
        Map<String, Object> sought = music(awaitEvent(memberUpdates, "MUSIC_SEEK"));
        assertThat(sought).containsEntry("playing", true).containsEntry("updatedBy", host.id());
        assertThat(number(sought, "positionMs")).isEqualTo(90_000);
        assertThat(number(sought, "playbackVersion")).isEqualTo(3);

        hostSession.send(playbackDestination(code), playback(first, false, 95_250, 3));
        Map<String, Object> paused = music(awaitEvent(memberUpdates, "MUSIC_PAUSE"));
        assertThat(paused).containsEntry("playing", false);
        assertThat(number(paused, "positionMs")).isEqualTo(95_250);
        assertThat(number(paused, "playbackVersion")).isEqualTo(4);

        // The room's details hold the same state, for whoever joins later
        Map<String, Object> details = music(getRoom(member.token(), code));
        assertThat(details).containsEntry("playing", false).containsEntry("playbackVersion", 4);
        assertThat(number(details, "positionMs")).isEqualTo(95_250);
    }

    @Test
    void aCommandMadeFromAnOlderStateCannotUndoSomeoneElsesChange() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);
        String first = addSong(host, code, SONG_ONE); // playbackVersion 1
        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(hostSession, musicTopic(code));
        BlockingQueue<Map<String, Object>> memberErrors = subscribeJson(memberSession, "/user/queue/errors");

        hostSession.send(playbackDestination(code), playback(first, true, 1_000, 1));
        assertThat(music(awaitEvent(updates, "MUSIC_PLAY"))).containsEntry("playbackVersion", 2);

        // The member pressed pause before the host's play reached them: refused, the play stands
        memberSession.send(playbackDestination(code), playback(first, false, 400, 1));
        Map<String, Object> error = await(memberErrors);
        assertThat(error).containsEntry("message", "Someone else changed the music at the same moment.")
                .containsEntry("destination", playbackDestination(code));
        assertNoMessage(updates, QUIET);
        assertThat(music(getRoom(member.token(), code))).containsEntry("playing", true);

        // The host's own quick changes all count, even made from the version they last saw (the
        // server may handle two messages of one connection in either order, as in video rooms)
        hostSession.send(playbackDestination(code), playback(first, false, 2_000, 2));
        hostSession.send(playbackDestination(code), playback(first, false, 9_000, 2));
        Map<String, Object> one = music(await(updates));
        Map<String, Object> other = music(await(updates));
        assertThat(List.of(number(one, "playbackVersion"), number(other, "playbackVersion")))
                .containsExactly(3L, 4L);
        assertThat(List.of(number(one, "positionMs"), number(other, "positionMs")))
                .containsExactlyInAnyOrder(2_000L, 9_000L);
        assertThat(one).containsEntry("playing", false);
        assertThat(other).containsEntry("playing", false);

        // Once the member is up to date, their command counts
        memberSession.send(playbackDestination(code), playback(first, true, 9_000, 4));
        assertThat(music(awaitEvent(updates, "MUSIC_PLAY"))).containsEntry("updatedBy", member.id());
    }

    @Test
    void aCommandForASongTheRoomLeftDoesNotTouchTheNextOne() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        String first = addSong(host, code, SONG_ONE);
        String second = addSong(host, code, SONG_TWO);
        StompSession session = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(session, musicTopic(code));
        BlockingQueue<Map<String, Object>> errors = subscribeJson(session, "/user/queue/errors");

        session.send(trackDestination(code), Map.of("trackId", second, "playing", true, "version", 1));
        Map<String, Object> changed = music(awaitEvent(updates, "MUSIC_TRACK_CHANGED"));
        assertThat(changed).containsEntry("currentTrackId", second).containsEntry("playing", true);
        assertThat(number(changed, "positionMs")).isZero();

        // Even from the same person (their seek made on the old song, arriving late)
        session.send(playbackDestination(code), playback(first, true, 60_000, 2));
        assertThat(await(errors)).containsEntry("message", "The room moved on to another song.");
        assertNoMessage(updates, QUIET);
        assertThat(music(getRoom(host.token(), code))).containsEntry("currentTrackId", second);
    }

    @Test
    void changingSongsStartsTheChosenSongForEveryoneAndRepeatsChangeNothing() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);
        String first = addSong(host, code, SONG_ONE);
        String second = addSong(host, code, SONG_TWO);
        String third = addSong(host, code, SONG_THREE);
        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(memberSession, musicTopic(code));
        BlockingQueue<Map<String, Object>> memberErrors = subscribeJson(memberSession, "/user/queue/errors");
        BlockingQueue<Map<String, Object>> hostErrors = subscribeJson(hostSession, "/user/queue/errors");

        hostSession.send(playbackDestination(code), playback(first, true, 30_000, 1));
        awaitEvent(updates, "MUSIC_PLAY"); // version 2

        // "Next", clicked twice, and pressed by the member at the same moment: one change
        hostSession.send(trackDestination(code), track(second, 2));
        hostSession.send(trackDestination(code), track(second, 2));
        memberSession.send(trackDestination(code), track(second, 2));
        Map<String, Object> changed = awaitEvent(updates, "MUSIC_TRACK_CHANGED");
        assertThat(changed).containsEntry("actorId", host.id());
        assertThat(music(changed)).containsEntry("currentTrackId", second).containsEntry("playing", true)
                .containsEntry("playbackVersion", 3);
        assertThat(number(music(changed), "positionMs")).isZero();
        assertNoMessage(updates, QUIET);
        assertNoMessage(memberErrors, Duration.ZERO);
        assertNoMessage(hostErrors, Duration.ZERO);

        // Picking another song from the queue made from an older state is refused, as any change is
        memberSession.send(trackDestination(code), track(third, 2));
        assertThat(await(memberErrors)).containsEntry("message", "Someone else changed the music at the same moment.");

        // Choosing the current song again, up to date, starts it over
        memberSession.send(playbackDestination(code), playback(second, true, 45_000, 3));
        awaitEvent(updates, "MUSIC_SEEK");
        memberSession.send(trackDestination(code), track(second, 4));
        Map<String, Object> restarted = music(awaitEvent(updates, "MUSIC_SEEK"));
        assertThat(restarted).containsEntry("currentTrackId", second);
        assertThat(number(restarted, "positionMs")).isZero();

        // A song that is not in the queue
        memberSession.send(trackDestination(code), track("00000000-0000-4000-8000-000000000000", 5));
        assertThat(await(memberErrors)).containsEntry("message", "That song is no longer in the queue.");

        // "playing" left out keeps the room as it was (playing)
        memberSession.send(trackDestination(code), Map.of("trackId", third, "version", 5));
        assertThat(music(awaitEvent(updates, "MUSIC_TRACK_CHANGED"))).containsEntry("currentTrackId", third)
                .containsEntry("playing", true);
    }

    @Test
    void theEndOfASongMovesTheRoomOnOnceWhoeverReportsIt() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host);
        joinRoom(member.token(), code);
        String first = addSong(host, code, SONG_ONE);
        String second = addSong(host, code, SONG_TWO);
        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(memberSession, musicTopic(code));
        BlockingQueue<Map<String, Object>> hostErrors = subscribeJson(hostSession, "/user/queue/errors");

        // A 2-second song, played from 1.5 s
        hostSession.send(playbackDestination(code), playback(first, true, 1_500, 1));
        awaitEvent(updates, "MUSIC_PLAY");

        // A player far ahead of the room (it says the song ended at 60 s) is not believed
        hostSession.send(endedDestination(code), Map.of("trackId", first, "positionMs", 60_000));
        assertNoMessage(updates, QUIET);

        // Both players reach the end: the room goes to the next song once, playing from its start
        Thread.sleep(200);
        hostSession.send(endedDestination(code), Map.of("trackId", first, "positionMs", 2_000));
        memberSession.send(endedDestination(code), Map.of("trackId", first, "positionMs", 2_000));
        Map<String, Object> next = music(awaitEvent(updates, "MUSIC_TRACK_CHANGED"));
        assertThat(next).containsEntry("currentTrackId", second).containsEntry("playing", true);
        assertThat(number(next, "positionMs")).isZero();
        assertNoMessage(updates, QUIET);
        assertNoMessage(hostErrors, Duration.ZERO);

        // The last song: the room stays paused at its end
        memberSession.send(playbackDestination(code), playback(second, true, 179_000, number(next, "playbackVersion")));
        awaitEvent(updates, "MUSIC_SEEK");
        Thread.sleep(200);
        memberSession.send(endedDestination(code), Map.of("trackId", second, "positionMs", 180_000));
        hostSession.send(endedDestination(code), Map.of("trackId", second, "positionMs", 180_000));
        Map<String, Object> end = music(awaitEvent(updates, "MUSIC_PAUSE"));
        assertThat(end).containsEntry("currentTrackId", second).containsEntry("playing", false);
        assertThat(number(end, "positionMs")).isEqualTo(180_000);
        assertNoMessage(updates, QUIET);
    }

    @Test
    void inAHostOnlyRoomOnlyTheHostControlsTheMusic() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = createRoom(host.token(),
                Map.of("name", "Host's set", "type", "MUSIC", "playbackControl", "HOST_ONLY"));
        joinRoom(member.token(), code);
        String first = addSong(host, code, SONG_ONE);
        String second = addSong(host, code, SONG_TWO);
        StompSession hostSession = connect(host.token(), code);
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(memberSession, musicTopic(code));
        BlockingQueue<Map<String, Object>> memberErrors = subscribeJson(memberSession, "/user/queue/errors");

        memberSession.send(playbackDestination(code), playback(first, true, 0, 1));
        assertThat(await(memberErrors)).containsEntry("message", "Only the host can control the music in this room");
        memberSession.send(trackDestination(code), track(second, 1));
        assertThat(await(memberErrors)).containsEntry("message", "Only the host can control the music in this room");
        memberSession.send(endedDestination(code), Map.of("trackId", first, "positionMs", 0));
        assertThat(await(memberErrors)).containsEntry("message", "Only the host can control the music in this room");
        assertNoMessage(updates, QUIET);

        // Buffering is about the member's own player: anyone may report it
        memberSession.send(bufferingDestination(code), Map.of("buffering", true));
        Map<String, Object> buffering = awaitEvent(updates, "MUSIC_BUFFERING");
        assertThat(buffering).containsEntry("actorId", member.id()).containsEntry("buffering", true)
                .doesNotContainKey("music");

        hostSession.send(playbackDestination(code), playback(first, true, 0, 1));
        assertThat(music(awaitEvent(updates, "MUSIC_PLAY"))).containsEntry("updatedBy", host.id());
    }

    @Test
    void someoneWhoConnectsMidSongGetsTheStateAndWorksOutWhereItIs() throws Exception {
        Guest host = guest("Host");
        Guest late = guest("Late");
        String code = musicRoom(host);
        String first = addSong(host, code, SONG_ONE);
        StompSession hostSession = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(hostSession, musicTopic(code));
        hostSession.send(playbackDestination(code), playback(first, true, 40_000, 1));
        awaitEvent(updates, "MUSIC_PLAY");
        Thread.sleep(500);

        joinRoom(late.token(), code);
        StompSession lateSession = connect(late.token(), code);
        BlockingQueue<Map<String, Object>> sync = subscribeJson(lateSession, "/app/rooms/" + code + "/music");
        Map<String, Object> event = await(sync);
        assertThat(event).containsEntry("type", "MUSIC_STATE_SYNC").containsEntry("roomCode", code);
        Map<String, Object> state = music(event);
        assertThat(state).containsEntry("playing", true).containsEntry("currentTrackId", first);
        // Where the song is now, by the server's clock: about 40.5 s
        long now = number(state, "positionMs") + number(state, "serverTime") - number(state, "updatedAt");
        assertThat(now).isCloseTo(40_500, within(400L));

        // The room's details say the same
        Map<String, Object> details = music(getRoom(late.token(), code));
        assertThat(details).containsEntry("playbackVersion", state.get("playbackVersion"));
    }

    @Test
    void videoRoomsTakeNoMusicCommandsAndMusicRoomsNoVideoCommands() throws Exception {
        Guest host = guest("Host");
        String videoCode = createRoom(host.token(), Map.of("name", "Movie night"));
        StompSession videoSession = connect(host.token(), videoCode);
        BlockingQueue<Map<String, Object>> videoErrors = subscribeJson(videoSession, "/user/queue/errors");
        videoSession.send(playbackDestination(videoCode), playback("00000000-0000-4000-8000-000000000000", true, 0, 0));
        assertThat(await(videoErrors)).containsEntry("message", "This is a video room: it plays videos, not songs");
        videoSession.send(bufferingDestination(videoCode), Map.of("buffering", true));
        assertThat(await(videoErrors)).containsEntry("message", "This is a video room: it plays videos, not songs");

        Guest dj = guest("DJ");
        String musicCode = musicRoom(dj);
        StompSession musicSession = connect(dj.token(), musicCode);
        BlockingQueue<Map<String, Object>> musicErrors = subscribeJson(musicSession, "/user/queue/errors");
        musicSession.send("/app/rooms/" + musicCode + "/playback", Map.of("playing", true, "positionMs", 0));
        assertThat(await(musicErrors)).containsEntry("message", "This is a music room: it plays songs, not videos");
    }

    @Test
    void commandsAreChecked() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host);
        StompSession session = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> errors = subscribeJson(session, "/user/queue/errors");

        session.send(playbackDestination(code), playback("00000000-0000-4000-8000-000000000000", true, 0, 0));
        assertThat(await(errors)).containsEntry("message", "Add a song first");

        String first = addSong(host, code, SONG_ONE);
        session.send(playbackDestination(code), playback(first, true, -5, 1));
        assertThat((String) await(errors).get("message")).contains("positionMs");
        session.send(playbackDestination(code), Map.of("playing", true, "positionMs", 0));
        assertThat((String) await(errors).get("message")).contains("trackId");
        session.send(trackDestination(code), Map.of("version", 1));
        assertThat((String) await(errors).get("message")).contains("trackId");
        session.send(bufferingDestination(code), Map.of());
        assertThat((String) await(errors).get("message")).isIn("buffering: must not be null", "Invalid message");
    }

    // ---- helpers ------------------------------------------------------------------------------

    private String musicRoom(Guest host) {
        return createRoom(host.token(), Map.of("name", "Listening party", "type", "MUSIC"));
    }

    /** Adds a song by its link and returns its id. */
    private String addSong(Guest who, String code, String url) {
        List<Map<String, Object>> queue = queue(post("/api/rooms/" + code + "/music/queue", who.token(),
                Map.of("url", url)));
        return (String) queue.get(queue.size() - 1).get("id");
    }

    private static Map<String, Object> playback(String trackId, boolean playing, long positionMs, long version) {
        Map<String, Object> command = new HashMap<>();
        command.put("trackId", trackId);
        command.put("playing", playing);
        command.put("positionMs", positionMs);
        command.put("version", version);
        return command;
    }

    private static Map<String, Object> track(String trackId, long version) {
        return Map.of("trackId", trackId, "version", version);
    }

    private static String musicTopic(String code) {
        return "/topic/rooms/" + code + "/music";
    }

    private static String playbackDestination(String code) {
        return "/app/rooms/" + code + "/music/playback";
    }

    private static String trackDestination(String code) {
        return "/app/rooms/" + code + "/music/track";
    }

    private static String endedDestination(String code) {
        return "/app/rooms/" + code + "/music/ended";
    }

    private static String bufferingDestination(String code) {
        return "/app/rooms/" + code + "/music/buffering";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> music(Map<String, Object> holder) {
        // The room's details and changes to the queue carry the whole music; changes to the
        // playback alone carry the playback only
        return (Map<String, Object>) (holder.containsKey("music") ? holder.get("music") : holder.get("playback"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> queue(Map<String, Object> music) {
        return (List<Map<String, Object>>) music.get("queue");
    }

    private static long number(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).longValue();
    }
}
