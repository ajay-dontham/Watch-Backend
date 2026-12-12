package com.watchparty.backend.service;

import com.watchparty.backend.dto.UploadChunkResponse;
import com.watchparty.backend.dto.UploadStatusResponse;
import com.watchparty.backend.storage.MediaStorage.SpaceReservation;

import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.time.Instant;
import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.IntStream;

/**
 * One chunked upload: which chunks arrived, and what became of it. Thread-safe.
 * <p>
 * Chunks are written straight into one part file, each at its own position, while holding the
 * {@link #fileLock}'s read lock (several at once). Finishing the upload, and deleting the part
 * file, take the write lock, so they never happen while a chunk is still being written.
 * <p>
 * A finished upload (stored, or refused) remembers its answer for a while, so a client that did
 * not get the answer to its last chunk, and sends it again, gets the same answer.
 */
final class UploadSession {

    enum State { RECEIVING, FINISHING, COMPLETED, FAILED }

    final ReentrantReadWriteLock fileLock = new ReentrantReadWriteLock();

    private final String uploadId;
    private final UploadKind kind;
    private final String roomCode;
    private final UUID ownerId;
    private final String filename;
    private final UploadTarget.Details details;
    private final long size;
    private final long chunkSize;
    private final int chunkCount;
    private final Path partFile;
    private final SpaceReservation reservation;

    private final BitSet received = new BitSet();
    private long receivedBytes;
    private int chunksInFlight;
    private State state = State.RECEIVING;
    private Instant lastActivityAt;
    private Instant finishedAt;
    private UploadChunkResponse result;
    private ResponseStatusException failure;
    private boolean partFileReleased;

    UploadSession(String uploadId, UploadKind kind, String roomCode, UUID ownerId, String filename,
                  UploadTarget.Details details, long size, long chunkSize, Path partFile, SpaceReservation reservation,
                  Instant now) {
        this.uploadId = uploadId;
        this.kind = kind;
        this.roomCode = roomCode;
        this.ownerId = ownerId;
        this.filename = filename;
        this.details = details;
        this.size = size;
        this.chunkSize = chunkSize;
        this.chunkCount = (int) ((size + chunkSize - 1) / chunkSize);
        this.partFile = partFile;
        this.reservation = reservation;
        this.lastActivityAt = now;
    }

    String uploadId() {
        return uploadId;
    }

    UploadKind kind() {
        return kind;
    }

    String roomCode() {
        return roomCode;
    }

    UUID ownerId() {
        return ownerId;
    }

    String filename() {
        return filename;
    }

    /** The title, and for songs what the browser read from the file. */
    UploadTarget.Details details() {
        return details;
    }

    long size() {
        return size;
    }

    long chunkSize() {
        return chunkSize;
    }

    int chunkCount() {
        return chunkCount;
    }

    Path partFile() {
        return partFile;
    }

    /** Where chunk {@code index} starts in the file. */
    long offsetOf(int index) {
        return index * chunkSize;
    }

    /** How long chunk {@code index} must be: {@code chunkSize}, except for the last one. */
    long expectedBytes(int index) {
        return index == chunkCount - 1 ? size - offsetOf(index) : chunkSize;
    }

    synchronized State state() {
        return state;
    }

    synchronized boolean isReceiving() {
        return state == State.RECEIVING;
    }

    synchronized boolean hasChunk(int index) {
        return received.get(index);
    }

    synchronized Instant lastActivityAt() {
        return lastActivityAt;
    }

    synchronized Instant finishedAt() {
        return finishedAt;
    }

    /** Takes one of the places for chunks arriving at the same time; false if they are all taken. */
    synchronized boolean tryBeginChunk(int maxInFlight, Instant now) {
        if (chunksInFlight >= maxInFlight) {
            return false;
        }
        chunksInFlight += 1;
        lastActivityAt = now;
        return true;
    }

    synchronized void endChunk(Instant now) {
        chunksInFlight -= 1;
        lastActivityAt = now;
    }

    /**
     * Records that a chunk was written. True for exactly one call: the one that made the file whole
     * (the session then moves to {@link State#FINISHING}). A chunk that already arrived counts once.
     */
    synchronized boolean receive(int index, Instant now) {
        lastActivityAt = now;
        if (state != State.RECEIVING || received.get(index)) {
            return false;
        }
        received.set(index);
        receivedBytes += expectedBytes(index);
        if (received.cardinality() == chunkCount) {
            state = State.FINISHING;
            return true;
        }
        return false;
    }

    synchronized void complete(UploadChunkResponse answer, Instant now) {
        state = State.COMPLETED;
        result = answer;
        finishedAt = now;
    }

    synchronized void fail(ResponseStatusException refusal, Instant now) {
        state = State.FAILED;
        failure = refusal;
        finishedAt = now;
    }

    /**
     * The answer of a finished upload, or null while it is still receiving. A refused upload throws
     * the refusal again.
     */
    synchronized UploadChunkResponse finishedAnswer() {
        if (state == State.FAILED) {
            throw failure;
        }
        return state == State.COMPLETED ? result : null;
    }

    /** The answer to a chunk while the upload is not complete yet. */
    synchronized UploadChunkResponse progress(int index) {
        return UploadChunkResponse.progress(index, received.cardinality(), receivedBytes);
    }

    synchronized UploadStatusResponse status() {
        List<Integer> indexes = IntStream.range(0, chunkCount).filter(received::get).boxed().toList();
        return new UploadStatusResponse(uploadId, size, chunkSize, chunkCount, received.cardinality(),
                receivedBytes, indexes, state == State.COMPLETED,
                result == null ? null : result.playback(), result == null ? null : result.music());
    }

    /**
     * Gives back the disk space and deletes the part file, unless that already happened. Waits a
     * moment for chunks still being written; if they do not finish, returns false and the periodic
     * cleanup tries again.
     */
    boolean releaseFile(java.util.function.Predicate<Path> deletePartFile, long waitMillis) {
        boolean locked;
        try {
            locked = fileLock.writeLock().tryLock(waitMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!locked) {
            return false;
        }
        try {
            synchronized (this) {
                if (partFileReleased) {
                    return true;
                }
            }
            reservation.close();
            if (!deletePartFile.test(partFile)) {
                return false;
            }
            synchronized (this) {
                partFileReleased = true;
            }
            return true;
        } finally {
            fileLock.writeLock().unlock();
        }
    }

    /** The part file became the stored file: nothing to delete any more, and its space is in use. */
    synchronized void partFileStored() {
        reservation.close();
        partFileReleased = true;
    }

    synchronized boolean partFileReleased() {
        return partFileReleased;
    }
}
