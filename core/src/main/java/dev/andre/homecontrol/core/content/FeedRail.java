package dev.andre.homecontrol.core.content;

import java.util.List;

/** A row of {@link HomeFeed}: one source's rail as it is cached now. {@code error} is set when it failed. */
public record FeedRail(String sourceId, String railId, String title, Status status, String error,
                       List<FeedTile> tiles) {

    public enum Status { LOADING, READY, FAILED }

    public FeedRail {
        tiles = List.copyOf(tiles);
    }
}
