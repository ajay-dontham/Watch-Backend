package com.watchparty.backend.storage;

import com.watchparty.backend.config.UploadProperties;
import com.watchparty.backend.model.RoomCode;
import com.watchparty.backend.model.VideoFileFormat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Keeps uploaded videos on local disk as {@code <dir>/<ROOM CODE>/<video id>.<extension>}.
 * Room codes and video ids are validated before they get here, so they are safe to use in paths.
 * <p>
 * Deletions are best effort: a file that is still being streamed cannot always be removed
 * (notably on Windows). Whatever is left behind is removed by the periodic cleanup of closed rooms.
 */
@Component
public class LocalVideoStorage implements VideoStorage {

    private static final Logger log = LoggerFactory.getLogger(LocalVideoStorage.class);

    // Never fill the disk completely
    private static final long MIN_FREE_BYTES = 1024L * 1024 * 1024;

    private final Path root;

    public LocalVideoStorage(UploadProperties properties) {
        this.root = properties.dir().toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create the upload folder " + root, e);
        }
        log.info("Uploaded videos are stored in {}", root);
    }

    @Override
    public boolean hasSpaceFor(long bytes) {
        try {
            return Files.getFileStore(root).getUsableSpace() - Math.max(0, bytes) >= MIN_FREE_BYTES;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void store(String roomCode, UUID videoId, VideoFileFormat format, MultipartFile file) throws IOException {
        Path roomDir = Files.createDirectories(roomDir(roomCode));
        // transferTo(File) lets the server move its temporary file instead of copying it again
        file.transferTo(roomDir.resolve(fileName(videoId, format)).toFile());
    }

    @Override
    public void store(String roomCode, UUID videoId, VideoFileFormat format, Path source) throws IOException {
        Path roomDir = Files.createDirectories(roomDir(roomCode));
        // The chunks arrived over HTTP and were assembled into a file: move it into place
        // (Files.move is a move when possible, a copy otherwise - no second read of the same data)
        Files.move(source, roomDir.resolve(fileName(videoId, format)));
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
    public void deleteOthers(String roomCode, UUID videoIdToKeep) {
        Path roomDir = roomDir(roomCode);
        if (!Files.isDirectory(roomDir)) {
            return;
        }
        String keepPrefix = videoIdToKeep + ".";
        try (Stream<Path> files = Files.list(roomDir)) {
            files.filter(file -> !file.getFileName().toString().startsWith(keepPrefix)).forEach(file -> {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    log.debug("Could not delete {} yet", file, e);
                }
            });
        } catch (IOException e) {
            log.warn("Could not clean up replaced videos of room {}", roomCode, e);
        }
    }

    @Override
    public void deleteRoom(String roomCode) {
        try {
            FileSystemUtils.deleteRecursively(roomDir(roomCode));
        } catch (IOException e) {
            log.debug("Could not delete the videos of room {} yet", roomCode, e);
        }
    }

    @Override
    public Set<String> roomsWithVideos() {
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

    private static String fileName(UUID videoId, VideoFileFormat format) {
        return videoId + "." + format.extension();
    }
}
