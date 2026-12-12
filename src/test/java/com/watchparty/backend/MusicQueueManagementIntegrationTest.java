package com.watchparty.backend;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.stomp.StompSession;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Managing a music room's queue: who may add, remove and reorder songs, what everyone in the room
 * is told, and that repeated or simultaneous changes stay consistent. Songs are direct audio links,
 * which need no provider lookup. Uses Redis database 2.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "app.rate-limit.enabled=false",
        "spring.data.redis.database=2"
})
class MusicQueueManagementIntegrationTest extends AbstractRoomIntegrationTest {

    private static final ParameterizedTypeReference<Map<String, Object>> JSON = new ParameterizedTypeReference<>() {
    };
    private static final Duration QUIET = Duration.ofMillis(700);

    private record Answer(HttpStatus status, Map<String, Object> body) {
    }

    @Test
    void aMusicRoomSaysWhoMayAddSongsAndHoldsToIt() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        // Everyone suggests songs; only the host plays them
        String djSet = createRoom(host.token(), Map.of("name", "DJ set", "type", "MUSIC",
                "playbackControl", "HOST_ONLY", "queueControl", "EVERYONE"));
        joinRoom(member.token(), djSet);

        assertThat(getRoom(member.token(), djSet)).containsEntry("playbackControl", "HOST_ONLY")
                .containsEntry("queueControl", "EVERYONE");
        assertThat(add(member, djSet, "member-pick").status()).isEqualTo(HttpStatus.OK);

        // Not said: as the playback (rooms and clients from before the setting keep their rules)
        String hostOnly = createRoom(host.token(), Map.of("name", "Mine", "type", "MUSIC",
                "playbackControl", "HOST_ONLY"));
        joinRoom(member.token(), hostOnly);
        assertThat(getRoom(member.token(), hostOnly)).containsEntry("queueControl", "HOST_ONLY");
        Answer refused = add(member, hostOnly, "nope");
        assertThat(refused.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(refused.body()).containsEntry("detail", "Only the host can add songs in this room");

        // Video rooms have no queue, and say nothing about it
        assertThat(getRoom(host.token(), createRoom(host.token()))).doesNotContainKey("queueControl");
    }

    @Test
    void theHostRemovesAnySongAndEveryoneIsTold() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host, "EVERYONE", "EVERYONE");
        joinRoom(member.token(), code);
        String first = id(add(host, code, "first"));
        String theirs = id(add(member, code, "theirs"));
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(memberSession, musicTopic(code));

        Answer removed = remove(host, code, theirs);

        assertThat(removed.status()).isEqualTo(HttpStatus.OK);
        assertThat(titles(removed.body())).containsExactly("first");
        Map<String, Object> event = awaitEvent(updates, "MUSIC_QUEUE_UPDATED");
        assertThat(event).containsEntry("actorId", host.id());
        assertThat(titles(music(event))).containsExactly("first");
        assertThat(number(music(event), "queueVersion")).isEqualTo(3);
        assertThat(music(event)).containsEntry("currentTrackId", first).containsEntry("playbackVersion", 1);

        // Removed twice (a double click, or two people at once): the second finds nothing to remove
        Answer again = remove(host, code, theirs);
        assertThat(again.status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(again.body()).containsEntry("detail", "That song is no longer in the queue.");
        assertNoMessage(updates, QUIET);
    }

    @Test
    void othersRemoveOnlyTheSongsTheyAdded() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host, "EVERYONE", "EVERYONE");
        joinRoom(member.token(), code);
        add(host, code, "playing-now");
        String hosts = id(add(host, code, "hosts"));
        String theirs = id(add(member, code, "theirs"));

        Answer refused = remove(member, code, hosts);
        assertThat(refused.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(refused.body()).containsEntry("detail", "Only the host can remove songs that others added");

        assertThat(remove(member, code, theirs).status()).isEqualTo(HttpStatus.OK);
        assertThat(titles(music(getRoom(host.token(), code)))).containsExactly("playing-now", "hosts");
    }

    @Test
    void removingTheSongThatPlaysMovesTheRoomOnForEveryone() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host, "EVERYONE", "EVERYONE");
        joinRoom(member.token(), code);
        String first = id(add(host, code, "first"));
        String second = id(add(member, code, "second"));
        StompSession hostSession = connect(host.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(hostSession, musicTopic(code));
        hostSession.send("/app/rooms/" + code + "/music/playback", playback(first, 30_000, 1));
        awaitEvent(updates, "MUSIC_PLAY");

        Answer removed = remove(host, code, first);

        Map<String, Object> event = awaitEvent(updates, "MUSIC_TRACK_CHANGED");
        assertThat(music(event)).containsEntry("currentTrackId", second).containsEntry("playing", true)
                .containsEntry("updatedBy", host.id());
        assertThat(number(music(event), "positionMs")).isZero();
        assertThat(number(music(event), "playbackVersion")).isEqualTo(3);
        assertThat(removed.body()).containsEntry("currentTrackId", second);

        // The last song, playing, removed: nothing left to play
        remove(host, code, second);
        Map<String, Object> empty = music(awaitEvent(updates, "MUSIC_TRACK_CHANGED"));
        assertThat(empty).doesNotContainKey("currentTrackId").containsEntry("playing", false);
        assertThat(titles(empty)).isEmpty();
    }

    @Test
    void theSongThatPlaysIsOnlyRemovedBySomeoneWhoMayControlTheMusic() {
        Guest host = guest("Host");
        Guest member = guest("Member");
        // The member may add songs, not control the playback
        String code = musicRoom(host, "HOST_ONLY", "EVERYONE");
        joinRoom(member.token(), code);
        String theirs = id(add(member, code, "theirs")); // the first song: the room's current one
        String later = id(add(member, code, "later"));

        Answer refused = remove(member, code, theirs);
        assertThat(refused.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(refused.body()).containsEntry("detail", "Only the host can remove the song that is playing in this room");
        // A song of theirs that is not playing, they may
        assertThat(remove(member, code, later).status()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void onlyTheHostReordersAndAMoveThatChangesNothingTellsNobody() throws Exception {
        Guest host = guest("Host");
        Guest member = guest("Member");
        String code = musicRoom(host, "EVERYONE", "EVERYONE");
        joinRoom(member.token(), code);
        String a = id(add(host, code, "a"));
        String b = id(add(host, code, "b"));
        String c = id(add(member, code, "c"));
        StompSession memberSession = connect(member.token(), code);
        BlockingQueue<Map<String, Object>> updates = subscribeJson(memberSession, musicTopic(code));

        Answer toTop = move(host, code, c, null);
        assertThat(toTop.status()).isEqualTo(HttpStatus.OK);
        assertThat(titles(toTop.body())).containsExactly("c", "a", "b");
        Map<String, Object> event = awaitEvent(updates, "MUSIC_QUEUE_UPDATED");
        assertThat(titles(music(event))).containsExactly("c", "a", "b");
        // The room stays on its song
        assertThat(music(event)).containsEntry("currentTrackId", a).containsEntry("playbackVersion", 1);

        assertThat(titles(move(host, code, c, b).body())).containsExactly("a", "b", "c");
        awaitEvent(updates, "MUSIC_QUEUE_UPDATED");
        // Asked again (a double click): where it is already
        Answer same = move(host, code, c, b);
        assertThat(same.status()).isEqualTo(HttpStatus.OK);
        assertThat(titles(same.body())).containsExactly("a", "b", "c");
        assertNoMessage(updates, QUIET);

        Answer member1 = move(member, code, c, null);
        assertThat(member1.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(member1.body()).containsEntry("detail", "Only the host can change the order of the queue");
        assertThat(move(host, code, c, c).status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(move(host, code, "00000000-0000-4000-8000-000000000000", a).status())
                .isEqualTo(HttpStatus.NOT_FOUND);
        Answer gone = move(host, code, c, "00000000-0000-4000-8000-000000000000");
        assertThat(gone.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat((String) gone.body().get("detail")).startsWith("The queue changed");
    }

    @Test
    void changesMadeAtTheSameMomentAreAllKept() throws Exception {
        Guest host = guest("Host");
        String code = musicRoom(host, "EVERYONE", "EVERYONE");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            ids.add(id(add(host, code, "song-" + i)));
        }

        // Four songs removed and one moved, all at once
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Answer>> answers = new ArrayList<>();
            for (String id : ids.subList(1, 5)) {
                answers.add(pool.submit(() -> {
                    start.await();
                    return remove(host, code, id);
                }));
            }
            answers.add(pool.submit(() -> {
                start.await();
                return move(host, code, ids.get(5), null);
            }));
            start.countDown();
            for (Future<Answer> answer : answers) {
                assertThat(answer.get().status()).isEqualTo(HttpStatus.OK);
            }
        } finally {
            pool.shutdownNow();
        }

        Map<String, Object> music = music(getRoom(host.token(), code));
        assertThat(titles(music)).containsExactly("song-5", "song-0");
        assertThat(number(music, "queueVersion")).isEqualTo(6 + 5);
    }

    @Test
    void onlyForPeopleInAMusicRoom() {
        Guest host = guest("Host");
        Guest outsider = guest("Outsider");
        String code = musicRoom(host, "EVERYONE", "EVERYONE");
        String song = id(add(host, code, "mine"));
        String videoRoom = createRoom(host.token());

        assertThat(remove(outsider, code, song).status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(move(outsider, code, song, null).status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(remove(host, videoRoom, song).status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exchange(HttpMethod.DELETE, "/api/rooms/" + code + "/music/queue/" + song, null, null)
                .getStatusCode().value()).isEqualTo(401);
        assertThat(titles(music(getRoom(host.token(), code)))).containsExactly("mine");
    }

    // ---- helpers ------------------------------------------------------------------------------

    private String musicRoom(Guest host, String playbackControl, String queueControl) {
        return createRoom(host.token(), Map.of("name", "Listening party", "type", "MUSIC",
                "playbackControl", playbackControl, "queueControl", queueControl));
    }

    /** Adds a direct link to "<name>.mp3", whose title is its name. */
    private Answer add(Guest who, String code, String name) {
        return call(HttpMethod.POST, "/api/rooms/" + code + "/music/queue", who,
                Map.of("url", "https://cdn.example.com/music/" + name + ".mp3"));
    }

    private Answer remove(Guest who, String code, String trackId) {
        return call(HttpMethod.DELETE, "/api/rooms/" + code + "/music/queue/" + trackId, who, null);
    }

    private Answer move(Guest who, String code, String trackId, String after) {
        Map<String, Object> body = new HashMap<>();
        body.put("after", after);
        return call(HttpMethod.PUT, "/api/rooms/" + code + "/music/queue/" + trackId + "/position", who, body);
    }

    private Answer call(HttpMethod method, String path, Guest who, Object body) {
        var request = http.method(method).uri(path).header("Authorization", "Bearer " + who.token());
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        ResponseEntity<Map<String, Object>> response = request.retrieve()
                .onStatus(status -> true, (req, res) -> { })
                .toEntity(JSON);
        return new Answer(HttpStatus.valueOf(response.getStatusCode().value()), response.getBody());
    }

    /** The id of the song added last. */
    private static String id(Answer added) {
        assertThat(added.status()).as(String.valueOf(added.body())).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> queue = queue(added.body());
        return (String) queue.get(queue.size() - 1).get("id");
    }

    private static Map<String, Object> playback(String trackId, long positionMs, long version) {
        return Map.of("trackId", trackId, "playing", true, "positionMs", positionMs, "version", version);
    }

    private static String musicTopic(String code) {
        return "/topic/rooms/" + code + "/music";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> music(Map<String, Object> holder) {
        return (Map<String, Object>) holder.get("music");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> queue(Map<String, Object> music) {
        return (List<Map<String, Object>>) music.get("queue");
    }

    private static List<String> titles(Map<String, Object> music) {
        return queue(music).stream().map(track -> (String) track.get("title")).toList();
    }

    private static long number(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).longValue();
    }
}
