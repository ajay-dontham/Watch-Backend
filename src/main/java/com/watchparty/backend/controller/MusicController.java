package com.watchparty.backend.controller;

import com.watchparty.backend.dto.LyricsResponse;
import com.watchparty.backend.dto.QueuePositionRequest;
import com.watchparty.backend.dto.TrackLinkRequest;
import com.watchparty.backend.dto.TrackPreview;
import com.watchparty.backend.dto.UploadChunkResponse;
import com.watchparty.backend.dto.UploadInitRequest;
import com.watchparty.backend.dto.UploadInitResponse;
import com.watchparty.backend.dto.UploadStatusResponse;
import com.watchparty.backend.model.MusicState;
import com.watchparty.backend.security.UserPrincipal;
import com.watchparty.backend.service.ChunkedUploadService;
import com.watchparty.backend.service.LyricsService;
import com.watchparty.backend.service.MusicService;
import com.watchparty.backend.service.MusicUploadService;
import com.watchparty.backend.service.MusicUploadService.StoredSong;
import com.watchparty.backend.service.RateLimiter;
import com.watchparty.backend.service.UploadKind;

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
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.UUID;

/**
 * A music room's queue. Changes are also broadcast to the room on {@code /topic/rooms/{code}/music}.
 * <pre>
 * POST   /api/rooms/{code}/music/resolve   {url}  what a link is: the song, and whether it can be played here
 *                                                (a Spotify song: also the same song on YouTube, with a key)
 * POST   /api/rooms/{code}/music/queue     {url}  adds the song to the end of the queue
 * DELETE /api/rooms/{code}/music/queue/{trackId}            removes a song from the queue
 * PUT    /api/rooms/{code}/music/queue/{trackId}/position   {after}  moves a song (after another, or to the top)
 *
 * POST   /api/rooms/{code}/music/upload/init                      starts a song upload (in chunks)
 * PUT    /api/rooms/{code}/music/upload/{uploadId}/chunks/{index}  one chunk; the last answers with the music
 * GET    /api/rooms/{code}/music/upload/{uploadId}                 which chunks arrived, or the result
 * DELETE /api/rooms/{code}/music/upload/{uploadId}                 gives up
 * GET    /api/rooms/{code}/music/file/{id}                         an uploaded song, unchanged, with ranges (no token)
 *
 * GET    /api/rooms/{code}/music/lyrics/{trackId}[?durationMs&amp;title&amp;artist]  the lyrics of a song in the queue
 * </pre>
 */
@RestController
@RequestMapping("/api/rooms/{code}/music")
public class MusicController {

    private final MusicService musicService;
    private final MusicUploadService musicUploads;
    private final ChunkedUploadService uploads;
    private final LyricsService lyrics;
    private final RateLimiter rateLimiter;

    public MusicController(MusicService musicService, MusicUploadService musicUploads, ChunkedUploadService uploads,
                           LyricsService lyrics, RateLimiter rateLimiter) {
        this.musicService = musicService;
        this.musicUploads = musicUploads;
        this.uploads = uploads;
        this.lyrics = lyrics;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/resolve")
    public TrackPreview resolve(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                @Valid @RequestBody TrackLinkRequest request) {
        rateLimiter.check(rateLimiter.limits().resolveTrack(), "resolve-track", principal.id(),
                "You are looking up songs too quickly.");
        return musicService.preview(principal, code, request.url());
    }

    @PostMapping("/queue")
    public MusicState addToQueue(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                 @Valid @RequestBody TrackLinkRequest request) {
        rateLimiter.check(rateLimiter.limits().addTrack(), "add-track", principal.id(),
                "You are adding songs too quickly.");
        return musicService.addTrack(principal, code, request.url());
    }

    /** Removes a song from the queue: the host any, others the ones they added (see MusicService). */
    @DeleteMapping("/queue/{trackId}")
    public MusicState removeFromQueue(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                      @PathVariable UUID trackId) {
        rateLimiter.check(rateLimiter.limits().editQueue(), "edit-queue", principal.id(),
                "You are changing the queue too quickly.");
        return musicService.removeTrack(principal, code, trackId);
    }

    /** Moves a song of the queue to right after another (or to the top): the host only. */
    @PutMapping(path = "/queue/{trackId}/position", consumes = MediaType.APPLICATION_JSON_VALUE)
    public MusicState moveInQueue(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                  @PathVariable UUID trackId, @RequestBody QueuePositionRequest request) {
        rateLimiter.check(rateLimiter.limits().editQueue(), "edit-queue", principal.id(),
                "You are changing the queue too quickly.");
        return musicService.moveTrack(principal, code, trackId, request.after());
    }

    /**
     * Starts uploading a song in chunks. Besides the file's name and size, the browser may send what it
     * read from the file (title, artist, album, duration), shown with the song.
     */
    @PostMapping(path = "/upload/init", consumes = MediaType.APPLICATION_JSON_VALUE)
    public UploadInitResponse startUpload(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                          @Valid @RequestBody UploadInitRequest request) {
        rateLimiter.check(rateLimiter.limits().upload(), "upload", principal.id(), "You are uploading files too quickly.");
        return uploads.start(principal, code, request, UploadKind.SONG);
    }

    @GetMapping("/upload/{uploadId}")
    public UploadStatusResponse uploadStatus(@AuthenticationPrincipal UserPrincipal principal,
                                             @PathVariable String code, @PathVariable String uploadId) {
        return uploads.status(principal, code, uploadId, UploadKind.SONG);
    }

    /**
     * One chunk, as the raw body, optionally with its SHA-256 in a Content-Digest header (a chunk that
     * does not match is refused and sent again). The chunk that completes the file answers with the
     * room's music, the song now in its queue.
     */
    @PutMapping(path = "/upload/{uploadId}/chunks/{index}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public UploadChunkResponse uploadChunk(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                           @PathVariable String uploadId, @PathVariable int index,
                                           @RequestHeader(value = "Content-Digest", required = false) String digest,
                                           HttpServletRequest request) throws IOException {
        rateLimiter.check(rateLimiter.limits().uploadChunk(), "upload-chunk", principal.id(),
                "You are sending upload chunks too quickly.");
        return uploads.receiveChunk(principal, code, uploadId, index, request.getContentLengthLong(), digest,
                request.getInputStream(), UploadKind.SONG);
    }

    @DeleteMapping("/upload/{uploadId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancelUpload(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                             @PathVariable String uploadId) {
        uploads.cancel(principal, code, uploadId, UploadKind.SONG);
    }

    /**
     * The lyrics of a song in the room's queue, for anyone in the room. {@code durationMs}: the
     * length the listener's player measured, used when the song itself does not say (it helps to
     * find lyrics timed for this very recording). {@code title} and {@code artist}: to search for
     * the song by another name, when its own found nothing.
     */
    @GetMapping("/lyrics/{trackId}")
    public LyricsResponse lyrics(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String code,
                                 @PathVariable UUID trackId,
                                 @RequestParam(required = false) Long durationMs,
                                 @RequestParam(required = false) String title,
                                 @RequestParam(required = false) String artist) {
        rateLimiter.check(rateLimiter.limits().lyrics(), "lyrics", principal.id(),
                "You are looking up lyrics too quickly.");
        return lyrics.lyricsFor(principal, code, trackId, new LyricsService.Hints(durationMs, title, artist));
    }

    /**
     * Streams an uploaded song, exactly as uploaded, with byte ranges. Public on purpose: an audio
     * element cannot send an Authorization header, so the unguessable id in the URL, which only room
     * members are told, is the key.
     */
    @GetMapping("/file/{id}")
    public ResponseEntity<Resource> streamSong(@PathVariable String code, @PathVariable UUID id,
                                               @RequestHeader(value = HttpHeaders.RANGE, required = false) String range)
            throws IOException {
        StoredSong song = musicUploads.find(code, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Song not found"));
        return MediaResponses.stream(song.resource(), song.contentType(), range);
    }
}
