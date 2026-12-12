package com.watchparty.backend.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * An audio file someone uploaded to a music room. Only its description is kept here: the file
 * itself is in the media storage ({@code objectKey}), byte for byte as it was uploaded, and is
 * deleted with its room (which then marks this record {@code deletedAt}).
 * <p>
 * Title, artist, album and duration were read by the uploader's browser from the file's own tags
 * and decoder; they are for display, never trusted for anything else.
 */
@Entity
@Table(name = "audio_files", indexes = @Index(name = "idx_audio_files_room", columnList = "roomCode"))
public class AudioFile {

    @Id
    private UUID id;

    @Column(nullable = false, length = 6)
    private String roomCode;

    @Column(nullable = false, length = 255)
    private String originalFilename;

    /** Where the file is in the media storage: {@code <ROOM CODE>/<id>.<extension>}. */
    @Column(nullable = false, length = 100)
    private String objectKey;

    @Column(nullable = false)
    private long sizeBytes;

    @Column(nullable = false, length = 50)
    private String mimeType;

    /** SHA-256 of the stored file, as hex, computed by the server after the upload was assembled. */
    @Column(nullable = false, length = 64)
    private String sha256;

    private Long durationMs;

    @Column(length = 200)
    private String title;

    @Column(length = 200)
    private String artist;

    @Column(length = 200)
    private String album;

    @Column(nullable = false)
    private UUID uploadedBy;

    @Column(nullable = false, length = 100)
    private String uploadedByName;

    @Column(nullable = false)
    private Instant uploadedAt;

    /** When the file was deleted (its room closed); null while it can be played. */
    private Instant deletedAt;

    protected AudioFile() {
        // for JPA
    }

    @SuppressWarnings("java:S107") // one value per column
    public AudioFile(UUID id, String roomCode, String originalFilename, String objectKey, long sizeBytes,
                     String mimeType, String sha256, Long durationMs, String title, String artist, String album,
                     UUID uploadedBy, String uploadedByName, Instant uploadedAt) {
        this.id = id;
        this.roomCode = roomCode;
        this.originalFilename = originalFilename;
        this.objectKey = objectKey;
        this.sizeBytes = sizeBytes;
        this.mimeType = mimeType;
        this.sha256 = sha256;
        this.durationMs = durationMs;
        this.title = title;
        this.artist = artist;
        this.album = album;
        this.uploadedBy = uploadedBy;
        this.uploadedByName = uploadedByName;
        this.uploadedAt = uploadedAt;
    }

    public UUID getId() {
        return id;
    }

    public String getRoomCode() {
        return roomCode;
    }

    public String getOriginalFilename() {
        return originalFilename;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public String getMimeType() {
        return mimeType;
    }

    public String getSha256() {
        return sha256;
    }

    public Long getDurationMs() {
        return durationMs;
    }

    public String getTitle() {
        return title;
    }

    public String getArtist() {
        return artist;
    }

    public String getAlbum() {
        return album;
    }

    public UUID getUploadedBy() {
        return uploadedBy;
    }

    public String getUploadedByName() {
        return uploadedByName;
    }

    public Instant getUploadedAt() {
        return uploadedAt;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void markDeleted(Instant when) {
        if (deletedAt == null) {
            deletedAt = when;
        }
    }

    /** The extension of the stored copy (the part of the key after the last dot). */
    public String storedExtension() {
        return objectKey.substring(objectKey.lastIndexOf('.') + 1);
    }
}
