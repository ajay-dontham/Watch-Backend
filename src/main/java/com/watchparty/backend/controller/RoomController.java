package com.watchparty.backend.controller;

import com.watchparty.backend.dto.CreateRoomRequest;
import com.watchparty.backend.dto.RoomPreview;
import com.watchparty.backend.dto.RoomResponse;
import com.watchparty.backend.dto.SetVideoRequest;
import com.watchparty.backend.dto.UploadChunkResponse;
import com.watchparty.backend.dto.UploadInitRequest;
import com.watchparty.backend.dto.UploadInitResponse;
import com.watchparty.backend.dto.UploadStatusResponse;
import com.watchparty.backend.exception.RoomNotFoundException;
import com.watchparty.backend.model.PlaybackState;
import com.watchparty.backend.model.RoomType;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.service.ChunkedUploadService;
import com.watchparty.backend.service.PlaybackService;
import com.watchparty.backend.service.PlaybackService.UploadAuthorization;
import com.watchparty.backend.service.RateLimiter;
import com.watchparty.backend.service.RoomPreviewService;
import com.watchparty.backend.service.RoomService;
import com.watchparty.backend.storage.MediaStorage.StoredVideo;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.io.IOException;
import java.net.URI;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Watch party rooms. Every endpoint except a room's preview and video streaming needs a Bearer token:
 * a registered user's token from /api/auth/login or a guest token from /api/auth/guest.
 * Live updates (playback sync, chat, room events) go over the WebSocket at /ws.
 */
@RestController
@RequestMapping("/api/rooms")
public class RoomController {

    private static final String TOO_MANY_UNKNOWN_ROOMS = "Too many room codes that do not exist. Check the code and try again later.";

    private final RoomService roomService;
    private final RoomPreviewService previews;
    private final PlaybackService playbackService;
    private final ChunkedUploadService uploads;
    private final RateLimiter rateLimiter;

    public RoomController(RoomService roomService, RoomPreviewService previews, PlaybackService playbackService,
                          ChunkedUploadService uploads, RateLimiter rateLimiter) {
        this.roomService = roomService;
        this.previews = previews;
        this.playbackService = playbackService;
        this.uploads = uploads;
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

    /**
     * Joins a room. With {@code ?type=VIDEO} or {@code ?type=MUSIC}, a room of the other type is refused
     * with 409 {@code ROOM_TYPE_MISMATCH} (naming its real type) and nothing changes.
     */
    @PostMapping("/{code}/join")
    public RoomResponse join(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                             @RequestParam(name = "type", required = false) RoomType type,
                             HttpServletRequest http) {
        rateLimiter.check(rateLimiter.limits().joinRoom(), "join-room", principal.id(),
                "You are joining rooms too quickly.");
        return lookingUp(http, () -> roomService.joinRoom(principal, code, type));
    }

    @GetMapping("/{code}")
    public RoomResponse get(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                            HttpServletRequest http) {
        return lookingUp(http, () -> roomService.getRoom(principal, code));
    }

    /**
     * Which room a code opens, before joining it: its name, kind, host, how many are in it and what
     * is on (see {@link RoomPreviewService}). Public: the sign-in and join pages ask before anyone has
     * a token. So it is limited per client address, and a code that does not exist counts against the
     * same limit as joining one: previews cannot find rooms faster than joining can.
     */
    @GetMapping("/{code}/preview")
    public RoomPreview preview(@PathVariable String code, HttpServletRequest http) {
        rateLimiter.check(rateLimiter.limits().roomPreview(), "room-preview", http.getRemoteAddr(),
                "You are looking up rooms too quickly.");
        return lookingUp(http, () -> previews.preview(code));
    }

    @PostMapping("/{code}/leave")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void leave(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                      HttpServletRequest http) {
        lookingUp(http, () -> {
            roomService.leaveRoom(principal, code);
            return null;
        });
    }

    /**
     * What stands in the way of finding rooms by trying codes: each address may try a limited number
     * of codes that do not exist, and once it has, every room lookup from it is refused for a while
     * (otherwise the answers for codes that do exist would still give them away).
     */
    private <T> T lookingUp(HttpServletRequest http, Supplier<T> lookup) {
        var limit = rateLimiter.limits().unknownRoom();
        rateLimiter.ensureNotUsedUp(limit, "unknown-room", http.getRemoteAddr(), TOO_MANY_UNKNOWN_ROOMS);
        try {
            return lookup.get();
        } catch (RoomNotFoundException e) {
            rateLimiter.check(limit, "unknown-room", http.getRemoteAddr(), TOO_MANY_UNKNOWN_ROOMS);
            throw e;
        }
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
        try (UploadAuthorization upload = playbackService.authorizeUpload(principal, code, request.getContentLengthLong())) {
            return playbackService.uploadVideo(principal, upload.roomCode(), request.getFile("file"),
                    request.getParameter("title"));
        }
    }

    /**
     * Starts a chunked upload of a video. The client then sends the file in pieces (see
     * {@link ChunkedUploadService}); the piece that completes it makes it the room's video.
     */
    @PostMapping(path = "/{code}/video/upload/init", consumes = MediaType.APPLICATION_JSON_VALUE)
    public UploadInitResponse startUpload(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                          @Valid @RequestBody UploadInitRequest request) {
        rateLimiter.check(rateLimiter.limits().upload(), "upload", principal.id(),
                "You are uploading videos too quickly.");
        return uploads.start(principal, code, request);
    }

    /** Which chunks of an upload arrived (to resume it), or, once complete, the room's new playback state. */
    @GetMapping("/{code}/video/upload/{uploadId}")
    public UploadStatusResponse uploadStatus(@AuthenticationPrincipal UserPrincipal principal,
                                             @PathVariable String code, @PathVariable String uploadId) {
        return uploads.status(principal, code, uploadId);
    }

    /**
     * One chunk of a chunked upload, as the raw request body (0-based {@code index}). Checked before
     * it is read, then streamed to disk: never held in memory. Sending a chunk again is harmless.
     */
    @PutMapping(path = "/{code}/video/upload/{uploadId}/chunks/{index}",
            consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public UploadChunkResponse uploadChunk(@AuthenticationPrincipal UserPrincipal principal,
                                           @PathVariable String code, @PathVariable String uploadId,
                                           @PathVariable int index, HttpServletRequest request) throws IOException {
        rateLimiter.check(rateLimiter.limits().uploadChunk(), "upload-chunk", principal.id(),
                "You are sending upload chunks too quickly.");
        return uploads.receiveChunk(principal, code, uploadId, index, request.getContentLengthLong(),
                request.getInputStream());
    }

    /** Gives up a chunked upload: what arrived is deleted. */
    @DeleteMapping("/{code}/video/upload/{uploadId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancelUpload(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                             @PathVariable String uploadId) {
        uploads.cancel(principal, code, uploadId);
    }

    /**
     * Streams an uploaded video, unchanged, with support for byte ranges (seeking).
     * Public on purpose: a browser's video element cannot send an Authorization header, so the
     * unguessable video id in the URL, which only room members are told, is the key.
     */
    @GetMapping("/{code}/video/file/{videoId}")
    public ResponseEntity<Resource> streamVideo(@PathVariable String code, @PathVariable UUID videoId,
                                                @RequestHeader(value = HttpHeaders.RANGE, required = false) String range)
            throws IOException {
        StoredVideo video = playbackService.loadUploadedVideo(code, videoId);
        return MediaResponses.stream(video.resource(), video.format().contentType(), range);
    }
}
