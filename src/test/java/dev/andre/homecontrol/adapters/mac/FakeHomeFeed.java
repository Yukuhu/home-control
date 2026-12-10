package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.core.content.FeedSnapshot;
import dev.andre.homecontrol.core.content.FeedTile;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.playback.ContentItem;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Rows the test sets, and changes it announces itself; remembers which rows were loaded again. */
final class FakeHomeFeed implements HomeFeed {

    private volatile FeedSnapshot snapshot = new FeedSnapshot(1, List.of());
    private final List<Consumer<Change>> listeners = new CopyOnWriteArrayList<>();
    final List<String> refreshed = new CopyOnWriteArrayList<>();

    void show(FeedSnapshot rows) {
        snapshot = rows;
    }

    /** Tells every subscriber, on the test's thread, as the rail cache does on its own. */
    void tell(Change change) {
        listeners.forEach(listener -> listener.accept(change));
    }

    int subscribers() {
        return listeners.size();
    }

    @Override
    public FeedSnapshot snapshot() {
        return snapshot;
    }

    @Override
    public Optional<ContentItem> item(String sourceId, String itemId) {
        return snapshot.rails().stream()
                .flatMap(rail -> rail.tiles().stream())
                .map(FeedTile::item)
                .filter(item -> item.sourceId().equals(sourceId) && item.id().equals(itemId))
                .findFirst();
    }

    @Override
    public boolean refresh(String sourceId, String railId) {
        boolean known = snapshot.rails().stream()
                .anyMatch(rail -> rail.sourceId().equals(sourceId) && rail.railId().equals(railId));
        if (known) {
            refreshed.add(sourceId + "/" + railId);
        }
        return known;
    }

    @Override
    public Subscription subscribe(Consumer<Change> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }
}
