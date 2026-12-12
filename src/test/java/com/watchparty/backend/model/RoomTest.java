package com.watchparty.backend.model;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Who may do what in a room. */
class RoomTest {

    private static final UUID HOST = UUID.randomUUID();
    private static final UUID GUEST = UUID.randomUUID();

    private static Room room(PlaybackControl playback, RoomType type, PlaybackControl queue) {
        return new Room("ABC234", "Room", HOST, "Host", Instant.EPOCH, playback, type, queue);
    }

    @Test
    void aMusicRoomCanLetEveryoneAddSongsWhileOnlyTheHostControlsThePlayback() {
        Room djSet = room(PlaybackControl.HOST_ONLY, RoomType.MUSIC, PlaybackControl.EVERYONE);

        assertThat(djSet.canAddSongs(GUEST)).isTrue();
        assertThat(djSet.canControlPlayback(GUEST)).isFalse();
        assertThat(djSet.canAddSongs(HOST)).isTrue();
        assertThat(djSet.canControlPlayback(HOST)).isTrue();
    }

    @Test
    void theHostCanAlwaysAddSongs() {
        Room hostOnly = room(PlaybackControl.EVERYONE, RoomType.MUSIC, PlaybackControl.HOST_ONLY);

        assertThat(hostOnly.canAddSongs(HOST)).isTrue();
        assertThat(hostOnly.canAddSongs(GUEST)).isFalse();
        assertThat(hostOnly.canControlPlayback(GUEST)).isTrue();
    }

    @Test
    void withoutTheSettingAddingSongsFollowsThePlaybackControlAsItUsedTo() {
        // A room stored before the setting existed, or created by a client that does not send it
        assertThat(room(PlaybackControl.HOST_ONLY, RoomType.MUSIC, null).queueControl())
                .isEqualTo(PlaybackControl.HOST_ONLY);
        assertThat(room(null, RoomType.MUSIC, null).queueControl()).isEqualTo(PlaybackControl.EVERYONE);
    }

    @Test
    void videoRoomsHaveNoQueue() {
        assertThat(room(PlaybackControl.EVERYONE, RoomType.VIDEO, PlaybackControl.HOST_ONLY).queueControl()).isNull();
        assertThat(room(PlaybackControl.EVERYONE, null, null).queueControl()).isNull();
    }
}
