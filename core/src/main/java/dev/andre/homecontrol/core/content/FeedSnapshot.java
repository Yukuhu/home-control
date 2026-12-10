package dev.andre.homecontrol.core.content;

import java.util.List;

/** Every row of {@link HomeFeed} in the user's order, as of {@code version}, which grows with every change. */
public record FeedSnapshot(long version, List<FeedRail> rails) {
    public FeedSnapshot {
        rails = List.copyOf(rails);
    }
}
