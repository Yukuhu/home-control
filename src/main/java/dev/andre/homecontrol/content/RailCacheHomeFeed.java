package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.FeedRail;
import dev.andre.homecontrol.core.content.FeedSnapshot;
import dev.andre.homecontrol.core.content.FeedTile;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * {@link HomeFeed} from the {@link RailCache}: the rows the dashboard shows, in the same order, for a device that
 * shows them itself (ADR 0010). The version grows when the list of rows changes; a change of one row keeps it.
 */
@Component
public class RailCacheHomeFeed implements HomeFeed {

    private static final Logger log = LoggerFactory.getLogger(RailCacheHomeFeed.class);

    private final RailCache cache;
    private final ContentSources sources;
    private final AtomicLong version = new AtomicLong(1);
    private final List<Consumer<Change>> listeners = new CopyOnWriteArrayList<>();

    public RailCacheHomeFeed(RailCache cache, ContentSources sources) {
        this.cache = cache;
        this.sources = sources;
    }

    @Override
    public FeedSnapshot snapshot() {
        // The cache starts loading what it has not loaded yet, and does not wait for it.
        return new FeedSnapshot(version.get(), cache.snapshots().stream().map(this::rail).toList());
    }

    @Override
    public Optional<ContentItem> item(String sourceId, String itemId) {
        return cache.peek().stream()
                .flatMap(snapshot -> snapshot.items().stream())
                .filter(item -> item.sourceId().equals(sourceId) && item.id().equals(itemId))
                .findFirst();
    }

    @Override
    public boolean refresh(String sourceId, String railId) {
        return cache.refresh(sourceId, railId).isPresent();
    }

    @Override
    public Subscription subscribe(Consumer<Change> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    @EventListener
    public void onRailsChanged(RailsChangedEvent event) {
        tell(new Change.Rails(version.incrementAndGet()));
    }

    @EventListener
    public void onRailUpdated(RailUpdatedEvent event) {
        tell(new Change.Rail(version.get(), rail(event.snapshot())));
    }

    private void tell(Change change) {
        for (Consumer<Change> listener : listeners) {
            try {
                listener.accept(change);
            } catch (RuntimeException e) {
                log.warn("A listener of the home feed failed", e);
            }
        }
    }

    private FeedRail rail(RailSnapshot snapshot) {
        Optional<ContentSource> source = sources.find(snapshot.sourceId());
        String name = source.map(ContentSource::displayName).orElse(snapshot.sourceId());
        List<FeedTile> tiles = snapshot.items().stream()
                .map(item -> new FeedTile(item, service(item, name),
                        source.flatMap(each -> each.deviceArtwork(item)).orElse(null),
                        source.flatMap(each -> each.deviceBackdrop(item)).orElse(null)))
                .toList();
        FeedRail.Status status = switch (snapshot.status()) {
            case LOADING -> FeedRail.Status.LOADING;
            case READY -> FeedRail.Status.READY;
            case FAILED -> FeedRail.Status.FAILED;
        };
        return new FeedRail(snapshot.sourceId(), snapshot.railId(), snapshot.descriptor().title(), status,
                status == FeedRail.Status.FAILED ? snapshot.error() : null, tiles);
    }

    /** The service an app link opens, by its display name; else the source's own name. */
    private static String service(ContentItem item, String sourceName) {
        return item.playables().stream()
                .filter(PlayableRef.AppLink.class::isInstance)
                .map(ref -> ((PlayableRef.AppLink) ref).service())
                .map(ServiceLinks::displayName)
                .flatMap(Optional::stream)
                .findFirst()
                .orElse(sourceName);
    }
}
