package com.watchparty.backend.repository;

import com.watchparty.backend.entity.AudioFile;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AudioFileRepository extends JpaRepository<AudioFile, UUID> {

    /** A file that can still be played, if it belongs to this room. */
    Optional<AudioFile> findByIdAndRoomCodeAndDeletedAtIsNull(UUID id, String roomCode);

    List<AudioFile> findByRoomCodeAndDeletedAtIsNull(String roomCode);

    /** Rooms that have songs not marked deleted (for the cleanup of rooms that are gone). */
    @Query("select distinct f.roomCode from AudioFile f where f.deletedAt is null")
    List<String> findRoomCodesWithLiveFiles();

    /** Its room closed: its files are deleted. Returns how many records this marked. */
    @Modifying
    @Transactional
    @Query("update AudioFile f set f.deletedAt = :when where f.roomCode = :roomCode and f.deletedAt is null")
    int markRoomDeleted(@Param("roomCode") String roomCode, @Param("when") Instant when);
}
