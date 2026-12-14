package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.MacAnswer;
import dev.andre.homecontrol.adapters.mac.protocol.MacConnection;
import dev.andre.homecontrol.adapters.mac.protocol.MacRequest;
import dev.andre.homecontrol.core.content.FeedRail;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.DevicePlayback;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * The requests of one connection to a Mac that listed {@code requests.v1} (ADR 0010): each answered once, on threads
 * of its own, never the session's loop. Only tiles and rows Home Control pushed, played only on this Mac. Within the
 * limits (two plays at a time and ten a minute, one preview and one refresh at a time); a request over them is
 * refused at once, never queued. Logs name a request by its id and source, never its item.
 *
 * <p>On a Mac that speaks {@code jellyfin.v1}, {@code jellyfinSourceId} names the source whose items the Mac's own
 * Jellyfin app plays, and a preview's {@code no} for such an item, which planning alone calls {@code maybe}, is
 * answered {@code maybe}: Home Control's {@code no} then says only that no Jellyfin app is open there yet. On the wire a
 * {@code no} lasts until the next snapshot of rows, and that Mac's Jellyfin session opens by itself a moment later, so
 * the tile stays playable and a {@code play} that really cannot work fails with its own reason. A {@code no} for
 * another source's item, or one that planning already gave, stays {@code no}. The launch recipe removes this rule.
 */
final class MacRequests implements AutoCloseable {

    static final int MAX_PLAYS_AT_ONCE = 2;
    static final int MAX_PLAYS_A_MINUTE = 10;
    static final String TOO_MANY = "Too many requests from this Mac";
    private static final int MAX_LABEL = 100;
    private static final int MAX_REASON = 200;
    private static final Logger log = LoggerFactory.getLogger(MacRequests.class);

    private final String deviceId;
    private final String deviceName;
    private final HomeFeed feed;
    private final DevicePlayback playback;
    private final MacConnection connection;
    private final Clock clock;
    /** The source of the items this Mac's own Jellyfin app plays; null when the Mac does not speak Jellyfin. */
    private final String jellyfinSourceId;
    private final ExecutorService workers;
    private final Object limits = new Object();
    private int playing; // guarded by limits
    private boolean previewing; // guarded by limits
    private boolean refreshing; // guarded by limits
    private final Deque<Instant> recentPlays = new ArrayDeque<>(); // guarded by limits

    MacRequests(String deviceId, String deviceName, HomeFeed feed, DevicePlayback playback, MacConnection connection,
                Clock clock, String jellyfinSourceId) {
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.feed = feed;
        this.playback = playback;
        this.connection = connection;
        this.clock = clock;
        this.jellyfinSourceId = jellyfinSourceId;
        this.workers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("mac-requests-" + deviceId).factory());
    }

    /**
     * Takes a request from the connection's listener, which may not send: a request over a limit is refused at once,
     * and every answer, a refusal included, is sent from a worker.
     */
    void take(MacRequest request) {
        boolean admitted = admit(request);
        try {
            workers.execute(() -> {
                if (!admitted) {
                    log.debug("Refused request {} from {}: too many at once", request.id(), deviceName);
                    answer(refusal(request));
                    return;
                }
                try {
                    answer(handle(request));
                } catch (RuntimeException e) {
                    log.warn("Answering request {} from {} failed", request.id(), deviceName, e);
                    answer(failure(request, e.getMessage()));
                } finally {
                    release(request);
                }
            });
        } catch (RejectedExecutionException _) {
            if (admitted) {
                release(request); // Closed: the connection has gone, and the Mac times out.
            }
        }
    }

    private MacAnswer handle(MacRequest request) {
        return switch (request) {
            case MacRequest.Play play -> play(play);
            case MacRequest.Preview preview -> preview(preview);
            case MacRequest.Refresh refresh -> refresh(refresh);
        };
    }

    private MacAnswer play(MacRequest.Play request) {
        Optional<ContentItem> item = feed.item(request.source(), request.item());
        if (item.isEmpty()) {
            return MacAnswer.PlayResult.failed(request.id(), "notFound", "Home Control no longer has this");
        }
        return switch (playback.play(deviceId, item.get(), request.fromStart())) {
            case DevicePlayback.Outcome.Played(String route) ->
                    MacAnswer.PlayResult.played(request.id(), route, service(item.get()));
            case DevicePlayback.Outcome.Failed(var failure, String reason) ->
                    MacAnswer.PlayResult.failed(request.id(), code(failure), reason(reason));
        };
    }

    private MacAnswer preview(MacRequest.Preview request) {
        Optional<ContentItem> item = feed.item(request.source(), request.item());
        if (item.isEmpty()) {
            return new MacAnswer.PreviewResult(request.id(), "no", null, null);
        }
        DevicePlayback.Preview preview = playback.preview(deviceId, item.get());
        if (preview.playable() == DevicePlayback.Playable.NO && jellyfinSourceId != null
                && jellyfinSourceId.equals(item.get().sourceId())
                && playback.playableHere(deviceId, item.get()) == DevicePlayback.Playable.MAYBE) {
            return new MacAnswer.PreviewResult(request.id(), "maybe", null, null);
        }
        if (preview.playable() == DevicePlayback.Playable.START_PAGE) {
            return new MacAnswer.PreviewResult(request.id(), "yes", "start-page", label(preview.description()));
        }
        return new MacAnswer.PreviewResult(request.id(), MacFeedWire.playableHere(preview.playable()),
                preview.routeKey(), label(preview.playable() == DevicePlayback.Playable.NO
                        ? preview.reason() : preview.description()));
    }

    private MacAnswer refresh(MacRequest.Refresh request) {
        Optional<FeedRail> rail = feed.snapshot().rails().stream()
                .filter(each -> MacFeedWire.key(each.sourceId(), each.railId()).equals(request.rail()))
                .findFirst();
        if (rail.isEmpty() || !feed.refresh(rail.get().sourceId(), rail.get().railId())) {
            return MacAnswer.RefreshResult.failed(request.id(), "notFound", "Home Control has no such row");
        }
        return MacAnswer.RefreshResult.done(request.id());
    }

    private static MacAnswer refusal(MacRequest request) {
        return failure(request, TOO_MANY);
    }

    private static MacAnswer failure(MacRequest request, String reason) {
        return switch (request) {
            case MacRequest.Play play -> MacAnswer.PlayResult.failed(play.id(), "failed", reason(reason));
            case MacRequest.Preview preview -> new MacAnswer.PreviewResult(preview.id(), "maybe", null, null);
            case MacRequest.Refresh refresh -> MacAnswer.RefreshResult.failed(refresh.id(), "failed", reason(reason));
        };
    }

    private boolean admit(MacRequest request) {
        synchronized (limits) {
            return switch (request) {
                case MacRequest.Play _ -> {
                    Instant now = clock.instant();
                    while (!recentPlays.isEmpty() && recentPlays.peekFirst().isBefore(now.minus(Duration.ofMinutes(1)))) {
                        recentPlays.pollFirst();
                    }
                    if (playing >= MAX_PLAYS_AT_ONCE || recentPlays.size() >= MAX_PLAYS_A_MINUTE) {
                        yield false;
                    }
                    playing++;
                    recentPlays.addLast(now);
                    yield true;
                }
                case MacRequest.Preview _ -> {
                    if (previewing) {
                        yield false;
                    }
                    previewing = true;
                    yield true;
                }
                case MacRequest.Refresh _ -> {
                    if (refreshing) {
                        yield false;
                    }
                    refreshing = true;
                    yield true;
                }
            };
        }
    }

    private void release(MacRequest request) {
        synchronized (limits) {
            switch (request) {
                case MacRequest.Play _ -> playing--;
                case MacRequest.Preview _ -> previewing = false;
                case MacRequest.Refresh _ -> refreshing = false;
            }
        }
    }

    private void answer(MacAnswer answer) {
        try {
            connection.answer(answer);
        } catch (IOException e) {
            log.debug("Could not answer request {} from {}: {}", answer.id(), deviceName, e.getMessage());
        }
    }

    private static String code(DevicePlayback.Failure failure) {
        return switch (failure) {
            case NOT_PLAYABLE_HERE -> "notPlayableHere";
            case NOT_FOUND -> "notFound";
            case UNREACHABLE -> "unreachable";
            case FAILED -> "failed";
        };
    }

    /** The service an app link opens, else the item's source when it is a service (Jellyfin), by display name. */
    private static String service(ContentItem item) {
        return item.playables().stream()
                .filter(PlayableRef.AppLink.class::isInstance)
                .map(ref -> ((PlayableRef.AppLink) ref).service())
                .map(ServiceLinks::displayName)
                .flatMap(Optional::stream)
                .findFirst()
                .or(() -> ServiceLinks.displayName(item.sourceId()))
                .orElse(null);
    }

    private static String label(String text) {
        return text == null || text.isBlank() ? null : MacFeedWire.cut(text, MAX_LABEL);
    }

    private static String reason(String text) {
        return text == null || text.isBlank() ? null : MacFeedWire.cut(text, MAX_REASON);
    }

    @Override
    public void close() {
        workers.shutdownNow();
    }
}
