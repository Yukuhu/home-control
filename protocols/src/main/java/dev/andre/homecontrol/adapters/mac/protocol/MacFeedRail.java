package dev.andre.homecontrol.adapters.mac.protocol;

import java.util.List;

/**
 * A row of {@code feed.v1} as it goes on the wire (protocol v1's FeedRail). {@code status} is {@code loading},
 * {@code ready} or {@code failed}; {@code error} and {@code source} may be null.
 */
public record MacFeedRail(String key, String title, String status, String error, String source,
                          List<MacFeedTile> items) {
    public MacFeedRail {
        items = List.copyOf(items);
    }
}
