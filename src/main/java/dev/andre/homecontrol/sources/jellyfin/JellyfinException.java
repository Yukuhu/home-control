package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.content.ContentSourceException;

/** A Jellyfin call failed; the message is user-facing and never contains a token. */
public class JellyfinException extends ContentSourceException {

    static final String NOT_CONNECTED = "Jellyfin is not connected";

    public JellyfinException(Kind kind, String message) {
        super(kind, message);
    }

    /** Thrown where a call needs the connection and Jellyfin has none. */
    static JellyfinException notConnected() {
        return new JellyfinException(Kind.INVALID_INPUT, NOT_CONNECTED);
    }

}
