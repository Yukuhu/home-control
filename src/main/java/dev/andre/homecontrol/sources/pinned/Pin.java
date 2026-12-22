package dev.andre.homecontrol.sources.pinned;

import dev.andre.homecontrol.core.playback.ContentKind;

import java.net.URI;
import java.time.Instant;
import java.util.Objects;

/** A user-pinned shortcut to a web/app link, shown in the Pinned rail. */
public record Pin(String id, URI url, String service, String title, String subtitle, URI artwork,
                  ContentKind kind, String upgradeOf, Instant createdAt) {

    /** The longest title a pin is saved with. */
    static final int MAX_TITLE = 120;

    public Pin {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    /** A title nobody typed, cut to {@link #MAX_TITLE} with "…" when it is longer. */
    static String shortened(String title) {
        if (title.length() <= MAX_TITLE) {
            return title;
        }
        int end = MAX_TITLE - 1;
        if (Character.isHighSurrogate(title.charAt(end - 1))) {
            end--;
        }
        return title.substring(0, end) + "…";
    }
}
