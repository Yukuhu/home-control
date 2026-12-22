package dev.andre.homecontrol.playback;

import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.FailureText;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.DelegatedRoute;
import dev.andre.homecontrol.core.playback.DeviceRoute;
import dev.andre.homecontrol.core.playback.Plan;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.PlayableResolver;
import dev.andre.homecontrol.core.playback.PlaybackPlanner;
import dev.andre.homecontrol.core.playback.Route;
import dev.andre.homecontrol.core.playback.RouteExecutor;
import dev.andre.homecontrol.core.playback.SourceRef;
import dev.andre.homecontrol.core.playback.UnroutableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Resolve, plan, execute, report. Commands are ephemeral: a failure here is final. An attempt that failed or found no
 * route leaves one line in the log; a play that throws leaves its line through the web layer's error handling.
 */
@Service
public class PlaybackService {

    private static final Logger log = LoggerFactory.getLogger(PlaybackService.class);

    private final DeviceQueries devices;
    private final DeviceCommands commands;
    private final PlaybackPlanner planner;
    private final List<PlayableResolver> resolvers;
    /** route key → the executor that runs it. */
    private final Map<String, RouteExecutor> executors;

    public PlaybackService(DeviceQueries devices, DeviceCommands commands, PlaybackPlanner planner) {
        this(devices, commands, planner, List.of(), List.of());
    }

    @Autowired
    public PlaybackService(DeviceQueries devices, DeviceCommands commands, PlaybackPlanner planner,
                           ObjectProvider<PlayableResolver> resolvers, ObjectProvider<RouteExecutor> executors) {
        this(devices, commands, planner, resolvers.orderedStream().toList(), executors.orderedStream().toList());
    }

    public PlaybackService(DeviceQueries devices, DeviceCommands commands, PlaybackPlanner planner,
                           List<PlayableResolver> resolvers, List<RouteExecutor> executors) {
        this.devices = devices;
        this.commands = commands;
        this.planner = planner;
        this.resolvers = List.copyOf(resolvers);
        this.executors = byKey(executors);
    }

    /** The route the item would take now, without playing it. May do I/O through resolvers. */
    public Route plan(ContentItem item, String deviceId) {
        Device device = device(deviceId);
        return plan(resolve(item, device, false)).first();
    }

    public Route play(ContentItem item, String deviceId) {
        Device device = device(deviceId);
        Route route = plan(resolve(item, device, false)).first();
        execute(route, device);
        return route;
    }

    /** {@link #preview(ContentItem, String, boolean)} of the usual play, which goes on where the household stopped. */
    public PlaybackPreview preview(ContentItem item, String deviceId) {
        return preview(item, deviceId, false);
    }

    /**
     * The route the item would take now plus every alternative, without playing anything. May do I/O through resolvers.
     * {@code fromStart} asks for a play from the item's start, wherever the household stopped it; an item whose source
     * keeps no such place plays as usual.
     */
    public PlaybackPreview preview(ContentItem item, String deviceId, boolean fromStart) {
        Device device = device(deviceId);
        Resolved resolved = resolve(item, device, fromStart);
        Plan plan = plan(resolved);
        return new PlaybackPreview(device, plan.routes(), plan.reason(), resolved.plays());
    }

    /** {@link #attempt(ContentItem, String, Set, boolean)} from where the household stopped. */
    public PlayAttempt attempt(ContentItem item, String deviceId, Set<String> skip) {
        return attempt(item, deviceId, skip, false);
    }

    /**
     * Plays the first route the item and device agree on that is not in {@code skip} (route keys,
     * spec §5.4), and reports what is left to try. Commands are ephemeral: a failure is final,
     * not retried automatically. {@code fromStart} as for {@link #preview(ContentItem, String, boolean)}: whoever tries
     * the next route says it again.
     */
    public PlayAttempt attempt(ContentItem item, String deviceId, Set<String> skip, boolean fromStart) {
        PlaybackPreview preview = preview(item, deviceId, fromStart);
        Device device = preview.device();
        List<Route> routes = preview.routes().stream().filter(route -> !skip.contains(route.key())).toList();
        if (routes.isEmpty()) {
            String reason = skip.isEmpty() ? preview.reason() : "no other way to play this";
            if (log.isInfoEnabled()) {
                log.info("Play of an item from {} on {} found no route: {}", item.sourceId(), device.id(),
                        FailureText.oneLine(reason));
            }
            return new PlayAttempt.Unroutable(device, reason);
        }
        Route route = routes.getFirst();
        List<Route> remaining = routes.subList(1, routes.size());
        try {
            execute(route, device);
            return new PlayAttempt.Played(device, route, remaining);
        } catch (DeviceOfflineException | UnsupportedActionException | ActionFailedException e) {
            // The route's key, never the route: its URL or LOAD can carry a key.
            if (log.isInfoEnabled()) {
                log.info("Play of an item from {} on {} through {} failed: {}", item.sourceId(), device.id(),
                        route.key(), FailureText.of(e));
            }
            return new PlayAttempt.Failed(device, route, remaining, e);
        }
    }

    /** {@code item} is what plays: the item asked for, unless a resolver said otherwise; then {@code plays} names it. */
    private record Resolved(ContentItem item, Set<Capability> capabilities, List<String> notes, String plays) {
    }

    private Resolved resolve(ContentItem item, Device device, boolean fromStart) {
        Set<Capability> capabilities = EnumSet.noneOf(Capability.class);
        capabilities.addAll(devices.capabilities(device.id()));
        List<PlayableRef> playables = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        ContentItem plays = null;
        for (PlayableRef offered : item.playables()) {
            PlayableRef ref = fromStart && offered instanceof SourceRef source ? source.fromStart() : offered;
            Optional<PlayableResolver> resolver = resolvers.stream().filter(r -> r.resolves(ref)).findFirst();
            if (resolver.isEmpty()) {
                playables.add(ref);
                continue;
            }
            PlayableResolver.Resolution resolution = resolver.get().resolve(ref, item, device, Set.copyOf(capabilities));
            playables.addAll(resolution.playables());
            capabilities.addAll(resolution.liveCapabilities());
            notes.addAll(resolution.notes());
            if (resolution.plays() != null) {
                plays = resolution.plays();
            }
        }
        // A renderer shows the title of what it plays: the episode's, not the series'.
        return new Resolved((plays == null ? item : plays).withPlayables(playables), capabilities, notes,
                plays == null ? null : name(plays));
    }

    /** An episode's subtitle names it ({@code S2:E5 · The Long Night}); its title is the series'. */
    private static String name(ContentItem plays) {
        return plays.kind() == ContentKind.EPISODE && plays.subtitle() != null ? plays.subtitle() : plays.title();
    }

    /** The planner's plan, its reason prefixed with the resolvers' notes when nothing routes. */
    private Plan plan(Resolved resolved) {
        String notes = String.join("; ", resolved.notes());
        if (resolved.item().playables().isEmpty()) {
            return new Plan(List.of(), notes.isEmpty() ? "This item has nothing playable" : notes);
        }
        Plan plan = planner.plan(resolved.item(), resolved.capabilities());
        if (plan.routes().isEmpty() && !notes.isEmpty()) {
            return new Plan(List.of(), notes + "; " + plan.reason());
        }
        return plan;
    }

    private void execute(Route route, Device device) {
        switch (route) {
            case DeviceRoute deviceRoute -> commands.execute(device.id(), deviceRoute.action());
            case DelegatedRoute delegated -> Optional.ofNullable(executors.get(delegated.key()))
                    .orElseThrow(() -> new UnroutableException(
                            device.name() + ": " + delegated.source() + " is switched off on this server"))
                    .execute(delegated, device);
            case Route.Unroutable(var reason) -> throw new UnroutableException(device.name() + ": " + reason);
        }
    }

    /** Each executor under every key it runs; two executors claiming one key is a wiring mistake. */
    private static Map<String, RouteExecutor> byKey(List<RouteExecutor> executors) {
        Map<String, RouteExecutor> byKey = new HashMap<>();
        for (RouteExecutor executor : executors) {
            for (String key : executor.keys()) {
                if (byKey.putIfAbsent(key, executor) != null) {
                    throw new IllegalStateException("Two route executors claim " + key);
                }
            }
        }
        return Map.copyOf(byKey);
    }

    private Device device(String deviceId) {
        return devices.device(deviceId)
                .orElseThrow(() -> new DeviceNotFoundException("No device with id " + deviceId));
    }
}
