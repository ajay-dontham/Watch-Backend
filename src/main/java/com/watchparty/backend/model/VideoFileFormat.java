package com.watchparty.backend.model;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Video files that can be uploaded. A file is accepted only if its extension is known AND its first
 * bytes really belong to that kind of video container, so a renamed HTML page or program is rejected.
 */
public enum VideoFileFormat implements MediaFormat {

    MP4("mp4", "video/mp4", Container.ISO_MEDIA),
    M4V("m4v", "video/mp4", Container.ISO_MEDIA),
    MOV("mov", "video/quicktime", Container.ISO_MEDIA),
    WEBM("webm", "video/webm", Container.MATROSKA),
    MKV("mkv", "video/x-matroska", Container.MATROSKA),
    OGV("ogv", "video/ogg", Container.OGG);

    /** How many bytes from the start of a file {@link #detect} needs. */
    public static final int HEADER_LENGTH = 12;

    private final String extension;
    private final String contentType;
    private final Container container;

    VideoFileFormat(String extension, String contentType, Container container) {
        this.extension = extension;
        this.contentType = contentType;
        this.container = container;
    }

    @Override
    public String extension() {
        return extension;
    }

    @Override
    public String contentType() {
        return contentType;
    }

    /** The format of an uploaded file, or empty if its name or content is not a supported video. */
    public static Optional<VideoFileFormat> detect(String filename, byte[] header) {
        if (filename == null || header == null) {
            return Optional.empty();
        }
        String extension = extensionOf(filename);
        return Arrays.stream(values())
                .filter(format -> format.extension.equals(extension))
                .filter(format -> format.container.matches(header))
                .findFirst();
    }

    /** Whether the file name ends in the extension of a supported video (its content is checked later). */
    public static boolean hasKnownExtension(String filename) {
        if (filename == null) {
            return false;
        }
        String extension = extensionOf(filename);
        return Arrays.stream(values()).anyMatch(format -> format.extension.equals(extension));
    }

    private static String extensionOf(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private enum Container {

        /** MP4 / QuickTime: a 4-byte box size followed by a 4-character box type. */
        ISO_MEDIA {
            private static final Set<String> FIRST_BOX_TYPES = Set.of("ftyp", "moov", "mdat", "free", "skip", "wide");

            @Override
            boolean matches(byte[] header) {
                return header.length >= 8
                        && FIRST_BOX_TYPES.contains(new String(header, 4, 4, StandardCharsets.US_ASCII));
            }
        },

        /** WebM / Matroska: starts with the EBML magic number. */
        MATROSKA {
            @Override
            boolean matches(byte[] header) {
                return startsWith(header, (byte) 0x1A, (byte) 0x45, (byte) 0xDF, (byte) 0xA3);
            }
        },

        OGG {
            @Override
            boolean matches(byte[] header) {
                return startsWith(header, (byte) 'O', (byte) 'g', (byte) 'g', (byte) 'S');
            }
        };

        abstract boolean matches(byte[] header);

        private static boolean startsWith(byte[] header, byte... magic) {
            return header.length >= magic.length && Arrays.equals(header, 0, magic.length, magic, 0, magic.length);
        }
    }
}
