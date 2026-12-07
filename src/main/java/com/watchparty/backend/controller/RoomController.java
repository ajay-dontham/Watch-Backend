package com.watchparty.backend.controller;

import com.watchparty.backend.dto.CreateRoomRequest;
import com.watchparty.backend.dto.RoomResponse;
import com.watchparty.backend.dto.SetVideoRequest;
import com.watchparty.backend.dto.UploadChunkResponse;
import com.watchparty.backend.dto.UploadInitRequest;
import com.watchparty.backend.dto.UploadInitResponse;
import com.watchparty.backend.dto.UploadStatusResponse;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.service.PlaybackService;
import com.watchparty.backend.service.RateLimiter;
import com.watchparty.backend.service.RoomService;
import com.watchparty.backend.storage.VideoStorage.StoredVideo;

import jakarta.validation.Valid;

import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.UUID;

/**
 * Watch party rooms. Every endpoint except video streaming needs a Bearer token: a registered
 * user's token from /api/auth/login or a guest token from /api/auth/guest.
 * Live updates (playback sync, chat, room events) go over the WebSocket at /ws.
 */
@RestController
@RequestMapping("/api/rooms")
public class RoomController {

    private final RoomService roomService;
    private final PlaybackService playbackService;
    private final RateLimiter rateLimiter;

    public RoomController(RoomService roomService, PlaybackService playbackService, RateLimiter rateLimiter) {
        this.roomService = roomService;
        this.playbackService = playbackService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping
    public ResponseEntity<RoomResponse> create(@AuthenticationPrincipal UserPrincipal principal,
                                               @Valid @RequestBody CreateRoomRequest request) {
        rateLimiter.check(rateLimiter.limits().createRoom(), "create-room", principal.id(),
                "You are creating rooms too quickly.");
        RoomResponse room = roomService.createRoom(principal, request);
        return ResponseEntity.created(URI.create("/api/rooms/" + room.code())).body(room);
    }

    @PostMapping("/{code}/join")
    public RoomResponse join(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code) {
        // Also what stands in the way of finding rooms by trying codes
        rateLimiter.check(rateLimiter.limits().joinRoom(), "join-room", principal.id(),
                "You are joining rooms too quickly.");
        return roomService.joinRoom(principal, code);
    }

    @GetMapping("/{code}")
    public RoomResponse get(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code) {
        return roomService.getRoom(principal, code);
    }

    @PostMapping("/{code}/leave")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void leave(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code) {
        roomService.leaveRoom(principal, code);
    }

    /** Chooses the video the room watches: a direct video URL or a YouTube link. */
    @PutMapping("/{code}/video")
    public PlaybackState setVideo(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                  @Valid @RequestBody SetVideoRequest request) {
        rateLimiter.check(rateLimiter.limits().setVideo(), "set-video", principal.id(),
                "You are changing the video too quickly.");
        return playbackService.setVideo(principal, code, request);
    }

    /**
     * Uploads a video file (multipart field "file", optional field "title") and makes it the room's video.
     * Multipart parsing is lazy (spring.servlet.multipart.resolve-lazily), so the permission check
     * happens before the file is read from the network.
     */
    @PostMapping(path = "/{code}/video/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public PlaybackState uploadVideo(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                     MultipartHttpServletRequest request) {
        // Like the permission check, before the file is read from the network
        rateLimiter.check(rateLimiter.limits().upload(), "upload", principal.id(),
                "You are uploading videos too quickly.");
        String roomCode = playbackService.authorizeUpload(principal, code, request.getContentLengthLong());
        return playbackService.uploadVideo(principal, roomCode, request.getFile("file"), request.getParameter("title"));
    }

    /**
     * Starts a chunked upload of a video (the client then sends the file in pieces and the server
     * assembles them when the last one arrived). The permission check comes first, so an upload that
     * is not allowed is never started.
     */
    @PostMapping(path = "/{code}/video/upload/init", consumes = MediaType.APPLICATION_JSON_VALUE)
    public UploadInitResponse initUpload(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                        @Valid @RequestBody UploadInitRequest request) {
        rateLimiter.check(rateLimiter.limits().upload(), "upload", principal.id(),
                "You are uploading videos too quickly.");
        return playbackService.initUpload(principal, code, request);
    }

    /** Status of an in-progress chunked upload (which chunks arrived), so a client can resume. */
    @GetMapping("/{code}/video/upload/{uploadId}")
    public UploadStatusResponse uploadStatus(@AuthenticationPrincipal UserPrincipal principal,
                                             @PathVariable String code, @PathVariable String uploadId) {
        return playbackService.uploadStatus(uploadId, principal);
    }

    /**
     * Receives one chunk of a chunked upload (multipart field "file" with the chunk's bytes, field
     * "index" its 0-based position in the file).
     */
    @PostMapping(path = "/{code}/video/upload/chunks/{uploadId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public UploadChunkResponse uploadChunk(@AuthenticationPrincipal UserPrincipal principal,
                                           @PathVariable String code, @PathVariable String uploadId,
                                           MultipartHttpServletRequest request) throws IOException {
        String indexValue = request.getParameter("index");
        org.springframework.web.multipart.MultipartFile file = request.getFile("file");
        if (indexValue == null || file == null) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing upload chunk");
        }
        final int index;
        try {
            index = Integer.parseInt(indexValue);
        } catch (NumberFormatException e) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid chunk index");
        }
        return playbackService.uploadChunk(uploadId, principal, index, file.getBytes());
    }

    /**
     * Streams an uploaded video, unchanged, with support for byte ranges (seeking).
     * Public on purpose: a browser's video element cannot send an Authorization header, so the
     * unguessable video id in the URL, which only room members are told, is the key.
     */
    @GetMapping("/{code}/video/file/{videoId}")
    public ResponseEntity<Resource> streamVideo(@PathVariable String code, @PathVariable UUID videoId) {
        StoredVideo video = playbackService.loadUploadedVideo(code, videoId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(video.format().contentType()))
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate())
                .body(video.resource());
    }
}
