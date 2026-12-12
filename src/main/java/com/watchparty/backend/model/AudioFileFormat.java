package com.watchparty.backend.model;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Audio files that can be uploaded to a music room. A file is accepted only if its extension is
 * known AND its first bytes really are that kind of audio, so a renamed page or program is refused.
 * The file is stored and served exactly as uploaded: nothing is converted, so it plays at its
 * original quality (bit rate, sample rate, lossless or not).
 * <p>
 * Browsers differ in what they play: MP3, M4A/AAC, WAV and FLAC everywhere current; Ogg (Vorbis,
 * Opus) everywhere but older Safari. The browser says so before uploading.
 */
public enum AudioFileFormat implements MediaFormat {

    MP3("mp3", "audio/mpeg", Signature.MPEG_AUDIO),
    M4A("m4a", "audio/mp4", Signature.ISO_MEDIA),
    AAC("aac", "audio/aac", Signature.ADTS),
    WAV("wav", "audio/wav", Signature.WAVE),
    FLAC("flac", "audio/flac", Signature.FLAC),
    OGG("ogg", "audio/ogg", Signature.OGG),
    OGA("oga", "audio/ogg", Signature.OGG),
    OPUS("opus", "audio/ogg", Signature.OGG);

    /** How many bytes from the start of a file {@link #detect} needs. */
    public static final int HEADER_LENGTH = 12;

    private final String extension;
    private final String contentType;
    private final Signature signature;

    AudioFileFormat(String extension, String contentType, Signature signature) {
        this.extension = extension;
        this.contentType = contentType;
        this.signature = signature;
    }

    @Override
    public String extension() {
        return extension;
    }

    @Override
    public String contentType() {
        return contentType;
    }

    /** The format of an uploaded file, or empty if its name or content is not supported audio. */
    public static Optional<AudioFileFormat> detect(String filename, byte[] header) {
        if (filename == null || header == null) {
            return Optional.empty();
        }
        String extension = extensionOf(filename);
        return Arrays.stream(values())
                .filter(format -> format.extension.equals(extension))
                .filter(format -> format.signature.matches(header))
                .findFirst();
    }

    /** Whether the file name ends in the extension of supported audio (its content is checked later). */
    public static boolean hasKnownExtension(String filename) {
        return filename != null && fromExtension(extensionOf(filename)).isPresent();
    }

    /** The format a stored file was saved as, from its extension. */
    public static Optional<AudioFileFormat> fromExtension(String extension) {
        return Arrays.stream(values()).filter(format -> format.extension.equals(extension)).findFirst();
    }

    private static String extensionOf(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private enum Signature {

        /** MP3: an ID3v2 tag, or straight away an MPEG audio frame (11 sync bits, a layer set). */
        MPEG_AUDIO {
            @Override
            boolean matches(byte[] header) {
                return startsWith(header, "ID3")
                        || (header.length >= 2 && (header[0] & 0xFF) == 0xFF && (header[1] & 0xE0) == 0xE0
                        && (header[1] & 0x06) != 0);
            }
        },

        /** M4A: an MP4 container, a 4-byte box size followed by a known box type. */
        ISO_MEDIA {
            @Override
            boolean matches(byte[] header) {
                if (header.length < 8) {
                    return false;
                }
                String box = new String(header, 4, 4, StandardCharsets.US_ASCII);
                return box.equals("ftyp") || box.equals("moov") || box.equals("mdat") || box.equals("free")
                        || box.equals("skip") || box.equals("wide");
            }
        },

        /** Raw AAC in ADTS frames (12 sync bits, layer 0), possibly after an ID3 tag. */
        ADTS {
            @Override
            boolean matches(byte[] header) {
                return startsWith(header, "ID3")
                        || (header.length >= 2 && (header[0] & 0xFF) == 0xFF && (header[1] & 0xF6) == 0xF0);
            }
        },

        /** WAV: a RIFF file of the WAVE kind. */
        WAVE {
            @Override
            boolean matches(byte[] header) {
                return startsWith(header, "RIFF") && header.length >= 12
                        && new String(header, 8, 4, StandardCharsets.US_ASCII).equals("WAVE");
            }
        },

        FLAC {
            @Override
            boolean matches(byte[] header) {
                return startsWith(header, "fLaC");
            }
        },

        /** Ogg (Vorbis, Opus, FLAC in Ogg). */
        OGG {
            @Override
            boolean matches(byte[] header) {
                return startsWith(header, "OggS");
            }
        };

        abstract boolean matches(byte[] header);

        private static boolean startsWith(byte[] header, String magic) {
            byte[] bytes = magic.getBytes(StandardCharsets.US_ASCII);
            return header.length >= bytes.length && Arrays.equals(header, 0, bytes.length, bytes, 0, bytes.length);
        }
    }
}
