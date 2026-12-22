package dev.andre.homecontrol.playback;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.playback.Route;

import java.util.List;

/**
 * What the play sheet shows before anything runs. {@code routes} empty iff {@code reason} is non-null. {@code plays}
 * names what plays when that is not the item itself, such as {@code S2:E5 · The Long Night} for a TV series; else null.
 */
public record PlaybackPreview(Device device, List<Route> routes, String reason, String plays) {
    public PlaybackPreview {
        routes = List.copyOf(routes);
    }

    public PlaybackPreview(Device device, List<Route> routes, String reason) {
        this(device, routes, reason, null);
    }

    /** Whether the play goes on from where the household stopped, so that one from the start plays something else. */
    public boolean resumes() {
        return !routes.isEmpty() && routes.getFirst().resumes();
    }
}
