package dev.andre.homecontrol.adapters.mac.protocol;

import java.time.Instant;

/**
 * A tile of {@code feed.v1} as it goes on the wire (protocol v1's FeedTile). {@code playableHere} is {@code yes},
 * {@code no} or {@code maybe}; {@code hintKey} is {@code startPage} or null. Everything else but the source, item,
 * kind and title may be null.
 */
public record MacFeedTile(String source, String item, String kind, String title, String subtitle, String artwork,
                          String backdrop, Double progress, Instant startsAt, Instant endsAt, String service,
                          String playableHere, String hintKey) {
}
