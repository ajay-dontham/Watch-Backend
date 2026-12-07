package com.watchparty.backend.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * One in-progress chunked upload: the parts of a video that have arrived so far, in a temporary
 * folder of the upload directory. An upload moves from here to the room's video folder once every
 * chunk has arrived and the file has been assembled.
 */
public final class UploadSession {

    public final String uploadId;
    public final String roomCode;
    public final String filename;
    public final String title;
    public final long size;
    public final long chunkSize;
    public final int chunkCount;
    public final Instant createdAt;
    private Instant lastActivityAt;
    public final UUID ownerId;

    private final Set<Integer> receivedIndexes = new HashSet<>();
    private long receivedBytes;

    public UploadSession(String uploadId, String roomCode, String filename, String title, long size,
                         long chunkSize, int chunkCount, UUID ownerId) {
        this.uploadId = uploadId;
        this.roomCode = roomCode;
        this.filename = filename;
        this.title = title;
        this.size = size;
        this.chunkSize = chunkSize;
        this.chunkCount = chunkCount;
        this.ownerId = ownerId;
        this.createdAt = Instant.now();
        this.lastActivityAt = this.createdAt;
    }

    public String uploadId() {
        return uploadId;
    }

    public String roomCode() {
        return roomCode;
    }

    public String filename() {
        return filename;
    }

    public String title() {
        return title;
    }

    public long size() {
        return size;
    }

    public long chunkSize() {
        return chunkSize;
    }

    public int chunkCount() {
        return chunkCount;
    }

    /** How many chunks have arrived, and how many bytes of the file that is. */
    public synchronized int receivedChunks() {
        return receivedIndexes.size();
    }

    public synchronized long receivedBytes() {
        return receivedBytes;
    }

    /** Indexes of chunks already received (sorted), so a client can resume after a drop. */
    public synchronized List<Integer> receivedIndexes() {
        List<Integer> indexes = new ArrayList<>(receivedIndexes);
        indexes.sort(Integer::compareTo);
        return indexes;
    }

    public synchronized boolean hasChunk(int index) {
        return receivedIndexes.contains(index);
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant lastActivityAt() {
        return lastActivityAt;
    }

    public UUID ownerId() {
        return ownerId;
    }

    /** Records one arrived chunk; returns true while the upload is complete. */
    public synchronized boolean receive(int index, long bytes, Instant now) {
        if (index < 0 || index >= chunkCount) {
            throw new IllegalArgumentException("Chunk " + index + " is out of range for a file of " + chunkCount + " chunks");
        }
        if (!receivedIndexes.add(index)) {
            return false; // the same chunk twice: nothing new arrived
        }
        receivedBytes += bytes;
        lastActivityAt = now;
        return receivedIndexes.size() == chunkCount;
    }

    /** The size the chunk at {@code index} must have had. */
    public long expectedBytes(int index) {
        if (index < chunkCount - 1) {
            return Math.min(chunkSize, size - index * chunkSize);
        }
        return size - (chunkCount - 1L) * chunkSize;
    }
}
