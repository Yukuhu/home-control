package dev.andre.homecontrol.playback;

import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.FailureText;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.DevicePlayback;
import dev.andre.homecontrol.core.playback.Plan;
import dev.andre.homecontrol.core.playback.PlaybackPlanner;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.Route;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import dev.andre.homecontrol.core.playback.SourceRef;
import dev.andre.homecontrol.core.playback.UnroutableException;
import dev.andre.homecontrol.storage.StorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/** {@link DevicePlayback} through the {@link PlaybackService}, for a device that plays on itself (ADR 0010). */
@Service
public class PlaybackServiceDevicePlayback implements DevicePlayback {

    private static final Logger log = LoggerFactory.getLogger(PlaybackServiceDevicePlayback.class);

    private final PlaybackService playback;
    private final PlaybackPlanner planner;
    private final DeviceQueries devices;

    public PlaybackServiceDevicePlayback(PlaybackService playback, PlaybackPlanner planner, DeviceQueries devices) {
        this.playback = playback;
        this.planner = planner;
        this.devices = devices;
    }

    @Override
    public Playable playableHere(String deviceId, ContentItem item) {
        Plan plan = planner.plan(item, devices.capabilities(deviceId));
        if (!plan.routes().isEmpty()) {
            return verdict(plan.routes().getFirst());
        }
        // A source's own reference routes only once its resolver has looked, which takes I/O.
        return item.playables().stream().anyMatch(SourceRef.class::isInstance) ? Playable.MAYBE : Playable.NO;
    }

    @Override
    public Preview preview(String deviceId, ContentItem item) {
        try {
            PlaybackPreview preview = playback.preview(item, deviceId);
            if (preview.routes().isEmpty()) {
                return new Preview(Playable.NO, null, null, preview.reason());
            }
            Route route = preview.routes().getFirst();
            String description = route.describe(item.kind());
            return new Preview(verdict(route), route.key(),
                    preview.plays() == null ? description : preview.plays() + " · " + description, null);
        } catch (DeviceNotFoundException e) {
            return new Preview(Playable.NO, null, null, e.getMessage());
        } catch (RuntimeException e) {
            // A resolver could not look now: nothing is known yet.
            return new Preview(Playable.MAYBE, null, null, e.getMessage());
        }
    }

    @Override
    public Outcome play(String deviceId, ContentItem item, boolean fromStart) {
        ContentItem played = fromStart ? item.withPlayables(fromStart(item.playables())) : item;
        try {
            return switch (playback.attempt(played, deviceId, Set.of())) {
                case PlayAttempt.Played attempt -> new Outcome.Played(attempt.route().key());
                case PlayAttempt.Unroutable attempt -> new Outcome.Failed(Failure.NOT_PLAYABLE_HERE, attempt.reason());
                case PlayAttempt.Failed attempt -> failed(attempt.cause());
            };
        } catch (RuntimeException e) {
            // An attempt logs its own outcome; this one ended without, such as a resolver that failed.
            logEnded(item, deviceId, e);
            return failed(e);
        }
    }

    /**
     * Like a play from the browser: a failure written for the user at INFO, a file at WARN. Anything else is a fault of
     * this server, whose message may quote a key: at WARN too, by its kind and where it was thrown.
     */
    private static void logEnded(ContentItem item, String deviceId, RuntimeException failure) {
        Level level = switch (failure) {
            case DeviceNotFoundException _, DeviceOfflineException _, UnsupportedActionException _,
                 ActionFailedException _, UnroutableException _, ContentSourceException _ -> Level.INFO;
            default -> Level.WARN;
        };
        if (log.isEnabledForLevel(level)) {
            String text = level == Level.INFO || failure instanceof StorageException
                    ? FailureText.of(failure) : FailureText.fault(failure);
            log.atLevel(level).log("Play of an item from {} on {} failed: {}", item.sourceId(), deviceId, text);
        }
    }

    private static Outcome failed(RuntimeException cause) {
        Failure failure = switch (cause) {
            case DeviceOfflineException _, ContentSourceException _ -> Failure.UNREACHABLE;
            case UnsupportedActionException _ -> Failure.NOT_PLAYABLE_HERE;
            case ActionFailedException _, DeviceNotFoundException _ -> Failure.FAILED;
            default -> Failure.FAILED;
        };
        return new Outcome.Failed(failure, cause.getMessage());
    }

    private static List<PlayableRef> fromStart(List<PlayableRef> playables) {
        return playables.stream()
                .map(ref -> ref instanceof SourceRef source ? source.fromStart() : ref)
                .toList();
    }

    /** A first route that only opens a service's start page says so. */
    private static Playable verdict(Route route) {
        return route instanceof Route.OpenAppLink link && ServiceLinks.isAppHome(link.uri())
                ? Playable.START_PAGE : Playable.YES;
    }
}
