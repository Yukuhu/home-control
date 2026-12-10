package dev.andre.homecontrol.core.content;

import dev.andre.homecontrol.core.playback.ContentItem;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * Home Control's rows for a device that shows them itself, such as a Mac (ADR 0010): the rows in the user's order,
 * a tile of them by its ids, and loading a row again. Only {@link #refresh} starts any I/O, and it does not wait.
 */
public interface HomeFeed {

    /** The rows as cached now; a row not loaded yet starts loading and is {@link FeedRail.Status#LOADING}. */
    FeedSnapshot snapshot();

    /** A tile of the current rows by its source's ids; empty for anything else. */
    Optional<ContentItem> item(String sourceId, String itemId);

    /** Starts loading the row again; false when there is no such row. */
    boolean refresh(String sourceId, String railId);

    /** Hears every change until the subscription is closed. Called on the thread that made the change. */
    Subscription subscribe(Consumer<Change> listener);

    /** What changed: the list of rows (a new snapshot is due), or one row of the snapshot of {@code version}. */
    sealed interface Change {
        record Rails(long version) implements Change {
        }

        record Rail(long version, FeedRail rail) implements Change {
        }
    }

    /** Ends a subscription; closing it twice does nothing. */
    interface Subscription extends AutoCloseable {
        @Override
        void close();
    }
}
