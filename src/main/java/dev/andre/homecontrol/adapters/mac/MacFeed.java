package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.MacConnection;
import dev.andre.homecontrol.adapters.mac.protocol.MacFeedRail;
import dev.andre.homecontrol.core.content.FeedSnapshot;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.DevicePlayback;
import dev.andre.homecontrol.core.playback.DevicePlayback.Playable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;

/**
 * Home Control's rows for one connection to a Mac that listed {@code feed.v1} (ADR 0010): the snapshot at once, again
 * whenever the list of rows changes, and {@code feed.rail} when one row does. Sends on a thread of its own, in order,
 * so that no rail cache thread waits for the Mac; nothing is queued for a later connection.
 */
final class MacFeed implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MacFeed.class);

    private final String deviceName;
    private final HomeFeed feed;
    private final MacConnection connection;
    private final Function<ContentItem, Playable> playable;
    private final ExecutorService sender;
    private HomeFeed.Subscription subscription;
    // Only the sender's thread uses these.
    private long sentVersion = -1;
    private final Map<String, MacFeedRail> sent = new HashMap<>();

    MacFeed(String deviceId, String deviceName, HomeFeed feed, DevicePlayback playback, MacConnection connection) {
        this.deviceName = deviceName;
        this.feed = feed;
        this.connection = connection;
        this.playable = item -> playback == null ? Playable.MAYBE : playback.playableHere(deviceId, item);
        this.sender = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("mac-feed-" + deviceId).factory());
    }

    void start() {
        subscription = feed.subscribe(change -> run(() -> changed(change)));
        run(this::sendSnapshot);
    }

    private void changed(HomeFeed.Change change) {
        switch (change) {
            case HomeFeed.Change.Rails _ -> sendSnapshot();
            // A row of an older or newer snapshot than the one sent: the whole snapshot again.
            case HomeFeed.Change.Rail(long version, var _) when version != sentVersion -> sendSnapshot();
            case HomeFeed.Change.Rail(long version, var rail) -> {
                MacFeedRail mapped = MacFeedWire.rail(rail, playable);
                MacFeedRail before = sent.get(mapped.key());
                // A row the snapshot did not carry comes with the next snapshot; an unchanged one is not sent.
                if (before == null || before.equals(mapped)) {
                    return;
                }
                send("a row", () -> connection.feedRail(version, mapped));
                sent.put(mapped.key(), mapped);
            }
        }
    }

    private void sendSnapshot() {
        FeedSnapshot snapshot = feed.snapshot();
        List<MacFeedRail> rails = MacFeedWire.rails(snapshot.rails(), playable);
        send("the rows", () -> connection.feedSnapshot(snapshot.version(), rails));
        sentVersion = snapshot.version();
        sent.clear();
        rails.forEach(rail -> sent.put(rail.key(), rail));
    }

    private interface Send {
        void run() throws IOException;
    }

    /** A failed send means the connection is going: the session notices that by itself. */
    private void send(String what, Send send) {
        try {
            send.run();
        } catch (IOException e) {
            log.debug("Could not send {} to {}: {}", what, deviceName, e.getMessage());
        }
    }

    private void run(Runnable task) {
        try {
            sender.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.warn("Sending Home Control's rows to {} failed", deviceName, e);
                }
            });
        } catch (RejectedExecutionException _) {
            // Closed: the connection has gone.
        }
    }

    @Override
    public void close() {
        if (subscription != null) {
            subscription.close();
        }
        sender.shutdownNow();
    }
}
