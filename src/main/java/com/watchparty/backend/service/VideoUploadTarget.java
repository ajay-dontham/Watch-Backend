package com.watchparty.backend.service;

import com.watchparty.backend.config.UploadProperties;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.VideoFileFormat;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.storage.MediaStorage;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.UUID;

/** Chunked uploads of a video room's video: the file becomes the room's video (see {@link PlaybackService}). */
@Component
class VideoUploadTarget implements UploadTarget {

    private final PlaybackService playbackService;
    private final MediaStorage mediaStorage;
    private final UploadProperties properties;

    VideoUploadTarget(PlaybackService playbackService, MediaStorage mediaStorage, UploadProperties properties) {
        this.playbackService = playbackService;
        this.mediaStorage = mediaStorage;
        this.properties = properties;
    }

    @Override
    public UploadKind kind() {
        return UploadKind.VIDEO;
    }

    @Override
    public String authorize(UserPrincipal user, String rawCode) {
        return playbackService.authorizeControl(user, rawCode);
    }

    @Override
    public long maxFileBytes() {
        return properties.maxFileBytes();
    }

    @Override
    public boolean hasKnownExtension(String filename) {
        return VideoFileFormat.hasKnownExtension(filename);
    }

    @Override
    public boolean looksRight(String filename, byte[] header) {
        return VideoFileFormat.detect(filename, header).isPresent();
    }

    @Override
    public String unsupportedMessage() {
        return PlaybackService.UNSUPPORTED_FILE;
    }

    @Override
    public boolean sameFileIsSameUpload() {
        return false;
    }

    @Override
    public Completion complete(UserPrincipal user, UploadSession session) throws IOException {
        VideoFileFormat format = VideoFileFormat.detect(session.filename(), ChunkedUploadService.readHeader(session.partFile()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, PlaybackService.UNSUPPORTED_FILE));
        UUID videoId = UUID.randomUUID(); // unguessable: it is the key to the video's URL
        mediaStorage.store(session.roomCode(), videoId, format, session.partFile());
        session.partFileStored();
        PlaybackState state = playbackService.useUploadedVideo(user, session.roomCode(), videoId,
                session.details().title());
        return new Completion(state, null);
    }
}
