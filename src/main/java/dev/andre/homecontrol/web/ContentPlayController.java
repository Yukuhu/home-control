package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.PinOffers;
import dev.andre.homecontrol.core.content.PinnedLinks;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.Route;
import dev.andre.homecontrol.playback.PlayAttempt;
import dev.andre.homecontrol.playback.PlaybackService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/**
 * Plays a source item on a device. The browser sends only {@code source} and {@code item}; the server
 * re-reads the item, so no playable reference or credential ever comes from or goes to the browser.
 */
@RestController
public class ContentPlayController {

    private static final String NO_DEVICE_PREFIX = "No device with id ";

    private static final int MAX_SKIP = 8;
    private static final int MAX_SKIP_LENGTH = 64;

    private final DeviceQueries devices;
    private final ContentSources sources;
    private final PlaybackService playback;
    private final ObjectProvider<PinnedLinks> pinnedLinks;

    public ContentPlayController(DeviceQueries devices, ContentSources sources, PlaybackService playback,
                                 ObjectProvider<PinnedLinks> pinnedLinks) {
        this.devices = devices;
        this.sources = sources;
        this.playback = playback;
        this.pinnedLinks = pinnedLinks;
    }

    @PostMapping(path = "/devices/{id}/play", params = {"source", "item"}, produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> play(@PathVariable String id, @RequestParam String source, @RequestParam String item) {
        ContentItem content = requireItem(id, source, item);
        return text(HttpStatus.OK, playback.play(content, id).describe(content.kind()));
    }

    @GetMapping(path = "/devices/{id}/route", params = {"source", "item"}, produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> route(@PathVariable String id, @RequestParam String source, @RequestParam String item) {
        ContentItem content = requireItem(id, source, item);
        Route route = playback.plan(content, id);
        return route instanceof Route.Unroutable(var reason)
                ? text(HttpStatus.UNPROCESSABLE_CONTENT, reason)
                : text(HttpStatus.OK, route.describe(content.kind()));
    }

    @GetMapping(path = "/devices/{id}/route-preview", params = {"source", "item"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RoutePreviewView> preview(@PathVariable String id, @RequestParam String source,
                                                    @RequestParam String item,
                                                    @RequestParam(required = false) String from) {
        boolean fromStart = fromStart(from);
        ContentItem content = requireItem(id, source, item);
        PinOfferView pin = pinnedLinks.getIfAvailable() == null ? null
                : PinOffers.offer(content).map(PinOfferView::of).orElse(null);
        return ResponseEntity.ok(RoutePreviewView.of(playback.preview(content, id, fromStart), pin, content.kind()));
    }

    @PostMapping(path = "/devices/{id}/play-attempt", params = {"source", "item"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<PlayResultView> attempt(@PathVariable String id, @RequestParam String source,
                                                  @RequestParam String item,
                                                  @RequestParam(name = "skip", required = false) List<String> skip,
                                                  @RequestParam(required = false) String from) {
        List<String> skips = skip == null ? List.of() : skip.stream().filter(s -> !s.isBlank()).toList();
        if (skips.size() > MAX_SKIP || skips.stream().anyMatch(s -> s.length() > MAX_SKIP_LENGTH)) {
            throw new IllegalArgumentException("Too many or too long route keys to skip");
        }
        boolean fromStart = fromStart(from);
        ContentItem content = requireItem(id, source, item);
        ContentKind kind = content.kind();
        return switch (playback.attempt(content, id, Set.copyOf(skips), fromStart)) {
            case PlayAttempt.Played(var device, var route, var remaining) -> ResponseEntity.ok(new PlayResultView(true, id, device.name(),
                    RouteView.of(route, kind), RouteView.of(first(remaining), kind),
                    route.describe(kind)));
            case PlayAttempt.Failed(var failedDevice, var failedRoute, var failedRemaining, var cause) -> ResponseEntity.status(statusOf(cause)).body(new PlayResultView(false, id,
                    failedDevice.name(), RouteView.of(failedRoute, kind), RouteView.of(first(failedRemaining), kind),
                    cause.getMessage()));
            case PlayAttempt.Unroutable(var unroutableDevice, var unroutableReason) -> ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(
                    new PlayResultView(false, id, unroutableDevice.name(), null, null,
                            unroutableDevice.name() + ": " + unroutableReason));
        };
    }

    /** {@code from=start} plays from the item's start; without {@code from} it goes on where the household stopped. */
    private static boolean fromStart(String from) {
        if (from == null) {
            return false;
        }
        if (!"start".equals(from)) {
            throw new IllegalArgumentException("A play can only be told to go from the start");
        }
        return true;
    }

    private static Route first(List<Route> routes) {
        return routes.isEmpty() ? null : routes.getFirst();
    }

    private static HttpStatus statusOf(RuntimeException cause) {
        return switch (cause) {
            case DeviceOfflineException _ -> HttpStatus.CONFLICT;
            case UnsupportedActionException _ -> HttpStatus.UNPROCESSABLE_CONTENT;
            default -> HttpStatus.BAD_GATEWAY;
        };
    }

    /**
     * The item, re-read from its source, for a device that exists. An unknown device, source or
     * item ends the request as a 404 with a plain-text reason, through {@link ErrorAdvice} and the handler below.
     */
    private ContentItem requireItem(String id, String source, String item) {
        if (devices.device(id).isEmpty()) {
            throw new DeviceNotFoundException(NO_DEVICE_PREFIX + id);
        }
        return sources.find(source).flatMap(found -> found.item(item))
                .orElseThrow(() -> new NoSuchContentException(
                        sources.find(source).isEmpty() ? "No content source " + source : "No such item"));
    }

    /** The source or item a request names does not exist. */
    private static final class NoSuchContentException extends RuntimeException {
        NoSuchContentException(String message) {
            super(message);
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> bad(IllegalArgumentException e) {
        return text(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    /** The other exceptions reach {@link ErrorAdvice}. */
    @ExceptionHandler(NoSuchContentException.class)
    public ResponseEntity<String> noSuchContent(NoSuchContentException e) {
        return text(HttpStatus.NOT_FOUND, e.getMessage());
    }

    private static ResponseEntity<String> text(HttpStatus status, String body) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_PLAIN).body(body);
    }
}
