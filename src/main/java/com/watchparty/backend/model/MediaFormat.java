package com.watchparty.backend.model;

/**
 * A kind of uploaded file (a video's or a song's): what its stored copy is called and what it is
 * served as. Implemented by {@link VideoFileFormat} and {@link AudioFileFormat}.
 */
public interface MediaFormat {

    /** The file extension the stored copy gets, lower case, without the dot. */
    String extension();

    /** The Content-Type it is served with. */
    String contentType();
}
