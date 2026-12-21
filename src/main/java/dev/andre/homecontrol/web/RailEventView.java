package dev.andre.homecontrol.web;

import dev.andre.homecontrol.content.RailSnapshot;

import java.time.Instant;

/**
 * The `rail` SSE payload: a summary only. When the version moved, the browser fetches the fragment, unless the content
 * version is the one it shows, when it only updates the rail's refreshing state.
 */
public record RailEventView(String sourceId, String railId, String status, long version, long contentVersion,
                           Instant fetchedAt, String error, boolean refreshing) {

    public static RailEventView of(RailSnapshot snapshot) {
        return new RailEventView(snapshot.sourceId(), snapshot.railId(), snapshot.status().name(),
                snapshot.version(), snapshot.contentVersion(), snapshot.fetchedAt(), snapshot.error(),
                snapshot.refreshing());
    }
}
