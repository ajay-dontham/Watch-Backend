package com.watchparty.backend.model;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Removing and moving songs in a music room's queue. */
class MusicStateTest {

    private static final UUID HOST = UUID.randomUUID();
    private static final UUID GUEST = UUID.randomUUID();
    private static final long NOW = 1_800_000_000_000L;

    private static MusicTrack song(String title) {
        return new MusicTrack(UUID.randomUUID(), title, null, null, null, null,
                new TrackSource(TrackProvider.DIRECT_URL, "https://cdn.example.com/" + title + ".mp3", null),
                HOST, "Host", Instant.EPOCH);
    }

    private final MusicTrack a = song("a");
    private final MusicTrack b = song("b");
    private final MusicTrack c = song("c");

    /** A queue a, b, c on song {@code current}, playing from 42 s, at versions 7 (playback) and 3 (queue). */
    private MusicState on(MusicTrack current, boolean playing) {
        return new MusicState(List.of(a, b, c), current.id(), playing, 42_000, 1.0, NOW - 5_000, HOST, 7, 3, null);
    }

    private static List<String> titles(MusicState state) {
        return state.queue().stream().map(MusicTrack::title).toList();
    }

    @Test
    void removingAnotherSongLeavesThePlaybackAlone() {
        MusicState before = on(a, true);

        MusicState after = before.withTrackRemoved(b.id(), GUEST, NOW);

        assertThat(titles(after)).containsExactly("a", "c");
        assertThat(after.currentTrackId()).isEqualTo(a.id());
        assertThat(after.playing()).isTrue();
        assertThat(after.positionMs()).isEqualTo(42_000);
        assertThat(after.updatedBy()).isEqualTo(HOST);
        assertThat(after.playbackVersion()).isEqualTo(7);
        assertThat(after.queueVersion()).isEqualTo(4);
    }

    @Test
    void removingTheSongThatPlaysGoesOnToTheNextAsTheRoomWas() {
        MusicState after = on(b, true).withTrackRemoved(b.id(), GUEST, NOW);

        assertThat(titles(after)).containsExactly("a", "c");
        assertThat(after.currentTrackId()).isEqualTo(c.id());
        assertThat(after.playing()).isTrue();
        assertThat(after.positionMs()).isZero();
        assertThat(after.updatedAt()).isEqualTo(NOW);
        assertThat(after.updatedBy()).isEqualTo(GUEST);
        assertThat(after.playbackVersion()).isEqualTo(8);
        assertThat(after.queueVersion()).isEqualTo(4);

        assertThat(on(b, false).withTrackRemoved(b.id(), GUEST, NOW).playing()).isFalse();
    }

    @Test
    void removingTheLastSongWhileItPlaysGoesBackToTheOneBeforePaused() {
        MusicState after = on(c, true).withTrackRemoved(c.id(), GUEST, NOW);

        assertThat(after.currentTrackId()).isEqualTo(b.id());
        assertThat(after.playing()).isFalse();
        assertThat(after.positionMs()).isZero();
    }

    @Test
    void removingTheOnlySongLeavesNothingPlaying() {
        MusicState one = new MusicState(List.of(a), a.id(), true, 5_000, 1.0, NOW, HOST, 2, 1, null);

        MusicState after = one.withTrackRemoved(a.id(), HOST, NOW);

        assertThat(after.queue()).isEmpty();
        assertThat(after.currentTrackId()).isNull();
        assertThat(after.playing()).isFalse();
        assertThat(after.playbackVersion()).isEqualTo(3);
    }

    @Test
    void movesASongAfterAnotherOrToTheTop() {
        MusicState before = on(b, true);

        MusicState down = before.withTrackMoved(a.id(), c.id());
        assertThat(titles(down)).containsExactly("b", "c", "a");
        assertThat(down.queueVersion()).isEqualTo(4);
        // The room stays on its song, wherever it is now, and its playback is untouched
        assertThat(down.currentTrackId()).isEqualTo(b.id());
        assertThat(down.playbackVersion()).isEqualTo(7);
        assertThat(down.positionMs()).isEqualTo(42_000);

        assertThat(titles(before.withTrackMoved(c.id(), null))).containsExactly("c", "a", "b");
        assertThat(titles(before.withTrackMoved(c.id(), a.id()))).containsExactly("a", "c", "b");
    }

    @Test
    void aMoveToWhereTheSongAlreadyIsChangesNothing() {
        MusicState before = on(a, false);

        assertThat(before.withTrackMoved(b.id(), a.id())).isSameAs(before);
        assertThat(before.withTrackMoved(a.id(), null)).isSameAs(before);
    }
}
