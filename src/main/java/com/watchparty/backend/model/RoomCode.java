package com.watchparty.backend.model;

import java.security.SecureRandom;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** Generates and validates the 6-character codes people use to join rooms. */
public final class RoomCode {

    // No 0/O or 1/I, so codes are easy to read out loud: 32^6 ≈ 1 billion combinations
    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    private static final int LENGTH = 6;
    private static final Pattern FORMAT = Pattern.compile("[A-Z0-9]{" + LENGTH + "}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private RoomCode() {
    }

    public static String generate() {
        char[] code = new char[LENGTH];
        for (int i = 0; i < LENGTH; i++) {
            code[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        }
        return new String(code);
    }

    /**
     * Case-insensitive: upper-cases and validates a user-supplied code.
     * Empty if it cannot be a room code, so malformed input never reaches a Redis key.
     */
    public static Optional<String> normalize(String rawCode) {
        if (rawCode == null) {
            return Optional.empty();
        }
        String code = rawCode.trim().toUpperCase(Locale.ROOT);
        return FORMAT.matcher(code).matches() ? Optional.of(code) : Optional.empty();
    }
}
