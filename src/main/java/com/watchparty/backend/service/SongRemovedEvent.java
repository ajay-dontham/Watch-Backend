package com.watchparty.backend.service;

import com.watchparty.backend.model.MusicTrack;

/**
 * A song left a music room's queue (published by {@link MusicService} once the queue is stored). An
 * uploaded song's file is then deleted ({@link MusicUploadService}): nobody can choose it again.
 */
public record SongRemovedEvent(String roomCode, MusicTrack track) {
}
