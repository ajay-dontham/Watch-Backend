package com.watchparty.backend.controller;

import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.time.Duration;

/**
 * Serves an uploaded file (a video, a song) unchanged, with byte ranges: Spring answers a Range
 * request with {@code 206} and just those bytes, so players can seek and the file is streamed from
 * disk, never read into memory.
 */
final class MediaResponses {

    private MediaResponses() {
    }

    static ResponseEntity<Resource> stream(Resource resource, String contentType, String range) throws IOException {
        long length = resource.contentLength();
        if (range != null && !isSatisfiable(range, length)) {
            // Spring would answer 416 with the whole file as its body; this answer has none
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header(HttpHeaders.CONTENT_RANGE, "bytes */" + length)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .build();
        }
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(contentType))
                .cacheControl(CacheControl.maxAge(Duration.ofHours(1)).cachePrivate())
                .body(resource);
    }

    // A Range header Spring can serve: well formed, and every range starts inside the file
    private static boolean isSatisfiable(String range, long length) {
        try {
            for (HttpRange part : HttpRange.parseRanges(range)) {
                long start = part.getRangeStart(length);
                if (start >= length || part.getRangeEnd(length) < start) {
                    return false;
                }
            }
            return true;
        } catch (IllegalArgumentException e) {
            return false; // malformed
        }
    }
}
