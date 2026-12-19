package dev.andre.homecontrol.themes;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** A presentation asset the catalog serves: its type and length are known, its bytes are read when it is served. */
public final class ThemeAsset {
    private final String contentType;
    private final long length;
    /** The asset itself when it is in memory, else null. */
    private final byte[] bytes;
    /** The file the asset is read from when it is stored, else null. */
    private final Path file;

    private ThemeAsset(String contentType, long length, byte[] bytes, Path file) {
        this.contentType = contentType;
        this.length = length;
        this.bytes = bytes;
        this.file = file;
    }

    /** Copies {@code bytes} once; nothing copies them again. */
    static ThemeAsset inMemory(String contentType, byte[] bytes) {
        return new ThemeAsset(contentType, bytes.length, bytes.clone(), null);
    }

    /** Read from {@code file} each time it is served; {@code length} is the length of the file that was validated. */
    static ThemeAsset stored(String contentType, Path file, long length) {
        return new ThemeAsset(contentType, length, null, file);
    }

    public String contentType() { return contentType; }

    public long length() { return length; }

    /**
     * A new stream over the whole asset, which the caller closes. A stored file is read only as it was validated: one
     * that is gone, became a symbolic link (which is not followed) or changed its length is {@link Unreadable}, and so
     * is a failure to read it, so that a caller can tell these from its own failures, such as a client that went away.
     */
    public InputStream open() throws Unreadable {
        if (bytes != null) return new ByteArrayInputStream(bytes);
        try {
            return new StoredInput(file, openStored());
        } catch (IOException e) {
            throw new Unreadable(file, e);
        }
    }

    /** The stored file, opened without following a link, if it still has the length that was validated. */
    private InputStream openStored() throws IOException {
        SeekableByteChannel channel = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        long size;
        try {
            size = channel.size();
        } catch (IOException e) {
            channel.close();
            throw e;
        }
        if (size != length) {
            channel.close();
            throw new IOException("it is " + size + " bytes long, not the " + length + " that were checked");
        }
        return Channels.newInputStream(channel);
    }

    @Override public String toString() {
        return "ThemeAsset[contentType=" + contentType + ", length=" + length + "]";
    }

    /** The stored file of an asset could not be opened or read as it was validated. */
    public static final class Unreadable extends IOException {
        private Unreadable(Path file, IOException cause) {
            super(file + " could not be read", cause);
        }
    }

    /** A stored file's stream, whose failures to read are {@link Unreadable}. */
    private static final class StoredInput extends FilterInputStream {
        private final Path file;

        StoredInput(Path file, InputStream input) {
            super(input);
            this.file = file;
        }

        @Override public int read() throws Unreadable {
            try {
                return in.read();
            } catch (IOException e) {
                throw new Unreadable(file, e);
            }
        }

        @Override public int read(byte[] buffer, int offset, int count) throws Unreadable {
            try {
                return in.read(buffer, offset, count);
            } catch (IOException e) {
                throw new Unreadable(file, e);
            }
        }

        @Override public long skip(long count) throws Unreadable {
            try {
                return in.skip(count);
            } catch (IOException e) {
                throw new Unreadable(file, e);
            }
        }
    }
}
