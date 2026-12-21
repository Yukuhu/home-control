package dev.andre.homecontrol.e2e;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.PlayableRef;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A searchable {@link ContentSource} that answers a search only once the test wakes it, as a library on a sleeping NAS
 * answers only once the NAS is up: the slow source of the search box. Awake, it finds "Bunny Archive"; made
 * unreachable, it fails the way a source whose server is off does; made on demand, it is searched only by the press of
 * a button, as YouTube is. It has no rails, so it shows only in search.
 */
public class FakeSleepingSource implements ContentSource {

    private static final ContentItem ARCHIVED = new ContentItem("archive-1", "archive", ContentKind.MOVIE,
            "Bunny Archive", "1999", null,
            List.of(new PlayableRef.StreamUrl(URI.create("http://127.0.0.1:9/archive.mp4"), "video/mp4")));

    private volatile CountDownLatch awake = new CountDownLatch(1);
    private volatile boolean unreachable;
    private volatile boolean onDemand;

    /** Asleep, reachable and searched as the user types again: the next search waits for {@link #wake()}. */
    public void sleep() {
        awake = new CountDownLatch(1);
        unreachable = false;
        onDemand = false;
    }

    public void wake() {
        awake.countDown();
    }

    /** From now on a search fails as an unreachable server's does. */
    public void unreachable() {
        unreachable = true;
    }

    /** From now on the search box offers a button for this source instead of asking it as the user types. */
    public void onDemand() {
        onDemand = true;
    }

    @Override
    public String id() {
        return "archive";
    }

    @Override
    public String displayName() {
        return "Archive";
    }

    @Override
    public List<RailDescriptor> rails() {
        return List.of();
    }

    @Override
    public Rail rail(String railId) {
        throw new IllegalArgumentException("Archive has no rail " + railId);
    }

    @Override
    public Optional<ContentItem> item(String itemId) {
        return ARCHIVED.id().equals(itemId) ? Optional.of(ARCHIVED) : Optional.empty();
    }

    @Override
    public boolean searchable() {
        return true;
    }

    @Override
    public boolean searchOnDemand() {
        return onDemand;
    }

    @Override
    public List<ContentItem> search(String query, int limit) {
        try {
            if (!awake.await(30, TimeUnit.SECONDS)) {
                throw new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Archive never woke up");
            }
        } catch (InterruptedException _) {
            // The search box gave up on it.
            Thread.currentThread().interrupt();
            throw new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Archive never woke up");
        }
        if (unreachable) {
            throw new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Archive is unreachable");
        }
        return ARCHIVED.title().toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT))
                ? List.of(ARCHIVED) : List.of();
    }
}
