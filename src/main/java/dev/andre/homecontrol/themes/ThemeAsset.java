package dev.andre.homecontrol.themes;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/** A presentation asset the catalog serves: its type and length are known, its bytes are read when it is served. */
public final class ThemeAsset {
    private final String contentType;
    private final byte[] bytes;

    private ThemeAsset(String contentType, byte[] bytes) {
        this.contentType = contentType;
        this.bytes = bytes;
    }

    /** Copies {@code bytes} once; nothing copies them again. */
    static ThemeAsset inMemory(String contentType, byte[] bytes) {
        return new ThemeAsset(contentType, bytes.clone());
    }

    public String contentType() { return contentType; }

    public long length() { return bytes.length; }

    /** A new stream over the whole asset, which the caller closes. */
    public InputStream open() throws IOException {
        return new ByteArrayInputStream(bytes);
    }

    @Override public String toString() {
        return "ThemeAsset[contentType=" + contentType + ", length=" + length() + "]";
    }
}
