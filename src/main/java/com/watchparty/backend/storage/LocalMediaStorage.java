package com.watchparty.backend.storage;

import com.watchparty.backend.config.UploadProperties;
import com.watchparty.backend.model.MediaFormat;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.VideoFileFormat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Keeps uploaded videos and songs on local disk as {@code <dir>/<ROOM CODE>/<file id>.<extension>}, and
 * uploads that arrive in parts as {@code <dir>/tmp/<upload id>.part} until they are complete.
 * Room codes, video ids and upload ids are validated or generated before they get here, so they
 * are safe to use in paths.
 * <p>
 * Deletions are best effort: a file that is still being streamed cannot always be removed
 * (notably on Windows). Whatever is left behind is removed by the periodic cleanup of closed rooms.
 */
@Component
public class LocalMediaStorage implements MediaStorage {

    private static final Logger log = LoggerFactory.getLogger(LocalMediaStorage.class);

    // Never fill the disk completely
    private static final long MIN_FREE_BYTES = 1024L * 1024 * 1024;
    private static final String PART_SUFFIX = ".part";

    private final Path root;
    private final Path partsDir;
    // Bytes promised to uploads in progress. Conservative: a part that is half written counts its
    // whole size here although half of it already uses the disk.
    private long reservedBytes;

    public LocalMediaStorage(UploadProperties properties) {
        this.root = properties.dir().toAbsolutePath().normalize();
        this.partsDir = root.resolve("tmp");
        try {
            Files.createDirectories(partsDir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create the upload folder " + root, e);
        }
        log.info("Uploaded videos and songs are stored in {}", root);
    }

    @Override
    public synchronized Optional<SpaceReservation> reserve(long bytes) {
        long size = Math.max(0, bytes);
        long usable;
        try {
            usable = Files.getFileStore(root).getUsableSpace();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (usable - reservedBytes - size < MIN_FREE_BYTES) {
            return Optional.empty();
        }
        reservedBytes += size;
        AtomicBoolean open = new AtomicBoolean(true);
        return Optional.of(() -> {
            if (open.getAndSet(false)) {
                release(size);
            }
        });
    }

    private synchronized void release(long bytes) {
        reservedBytes -= bytes;
    }

    @Override
    public void store(String roomCode, UUID fileId, MediaFormat format, MultipartFile file) throws IOException {
        Path roomDir = Files.createDirectories(roomDir(roomCode));
        // transferTo(File) lets the server move its temporary file instead of copying it again
        file.transferTo(roomDir.resolve(fileName(fileId, format)).toFile());
    }

    @Override
    public void store(String roomCode, UUID fileId, MediaFormat format, Path partFile) throws IOException {
        Path roomDir = Files.createDirectories(roomDir(roomCode));
        // Same disk: a rename, not a copy
        Files.move(partFile, roomDir.resolve(fileName(fileId, format)), StandardCopyOption.ATOMIC_MOVE);
    }

    @Override
    public Path newPartFile(String uploadId) throws IOException {
        Files.createDirectories(partsDir);
        return Files.createFile(partsDir.resolve(uploadId + PART_SUFFIX));
    }

    @Override
    public boolean deletePartFile(Path partFile) {
        try {
            Files.deleteIfExists(partFile);
            return true;
        } catch (IOException e) {
            log.debug("Could not delete {} yet", partFile, e);
            return false;
        }
    }

    @Override
    public void deleteAllPartFiles() {
        try (Stream<Path> files = Files.list(partsDir)) {
            long deleted = files.filter(file -> file.getFileName().toString().endsWith(PART_SUFFIX))
                    .filter(this::deletePartFile)
                    .count();
            if (deleted > 0) {
                log.info("Deleted {} unfinished upload(s) left from before the restart", deleted);
            }
        } catch (IOException e) {
            log.warn("Could not clean up unfinished uploads in {}", partsDir, e);
        }
    }

    @Override
    public Optional<StoredVideo> find(String roomCode, UUID videoId) {
        Path roomDir = roomDir(roomCode);
        for (VideoFileFormat format : VideoFileFormat.values()) {
            Path file = roomDir.resolve(fileName(videoId, format));
            if (Files.isRegularFile(file)) {
                return Optional.of(new StoredVideo(new FileSystemResource(file), format));
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<Resource> findFile(String roomCode, UUID fileId, MediaFormat format) {
        Path file = roomDir(roomCode).resolve(fileName(fileId, format));
        return Files.isRegularFile(file) ? Optional.of(new FileSystemResource(file)) : Optional.empty();
    }

    @Override
    public void delete(String roomCode, UUID fileId, MediaFormat format) {
        Path file = roomDir(roomCode).resolve(fileName(fileId, format));
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.debug("Could not delete {} yet", file, e);
        }
    }

    @Override
    public void delete(String roomCode, UUID videoId) {
        for (VideoFileFormat format : VideoFileFormat.values()) {
            Path file = roomDir(roomCode).resolve(fileName(videoId, format));
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                log.debug("Could not delete {} yet", file, e);
            }
        }
    }

    @Override
    public boolean deleteRoom(String roomCode) {
        try {
            return FileSystemUtils.deleteRecursively(roomDir(roomCode));
        } catch (IOException e) {
            log.debug("Could not delete the videos of room {} yet", roomCode, e);
            return true; // it has files, which will be deleted later
        }
    }

    @Override
    public long bytesStored(String roomCode) {
        Path dir = roomDir(roomCode);
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile).mapToLong(file -> {
                try {
                    return Files.size(file);
                } catch (IOException e) {
                    return 0; // deleted meanwhile
                }
            }).sum();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Set<String> roomsWithFiles() {
        try (Stream<Path> dirs = Files.list(root)) {
            return dirs.filter(Files::isDirectory)
                    .map(dir -> dir.getFileName().toString())
                    // only folders this class created: never touch anything else that might be in there
                    .filter(name -> RoomCode.normalize(name).filter(name::equals).isPresent())
                    .collect(Collectors.toSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path roomDir(String roomCode) {
        return root.resolve(roomCode);
    }

    private static String fileName(UUID fileId, MediaFormat format) {
        return fileId + "." + format.extension();
    }
}
