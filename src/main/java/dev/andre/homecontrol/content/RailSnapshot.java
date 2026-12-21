package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * One cached rail as the dashboard shows it. {@code items} are the last good items, even when FAILED.
 * {@code version} moves with every change; {@code contentVersion} is the version at which what the dashboard shows of
 * the rail, its status, items and error, last changed. A refresh that only marks the rail as refreshing, finds the
 * same items again or fails for the same reason again leaves it, so an open dashboard updates such a rail where it is
 * instead of fetching and replacing it.
 */
public record RailSnapshot(RailDescriptor descriptor, RailStatus status, List<ContentItem> items,
                           Instant fetchedAt, String error, boolean refreshing, long version, long contentVersion) {

    public RailSnapshot {
        items = items == null ? List.of() : List.copyOf(items);
    }

    /** A snapshot whose content is new with {@code version}. */
    public RailSnapshot(RailDescriptor descriptor, RailStatus status, List<ContentItem> items,
                        Instant fetchedAt, String error, boolean refreshing, long version) {
        this(descriptor, status, items, fetchedAt, error, refreshing, version, version);
    }

    static RailSnapshot loading(RailDescriptor descriptor, long version) {
        return new RailSnapshot(descriptor, RailStatus.LOADING, List.of(), null, null, false, version);
    }

    public String sourceId() {
        return descriptor.sourceId();
    }

    public String railId() {
        return descriptor.id();
    }

    public String key() {
        return key(descriptor);
    }

    public static String key(RailDescriptor descriptor) {
        return descriptor.sourceId() + "/" + descriptor.id();
    }

    public boolean hasItems() {
        return !items.isEmpty();
    }

    RailSnapshot refreshing(long newVersion) {
        return new RailSnapshot(descriptor, status, items, fetchedAt, error, true, newVersion, contentVersion);
    }

    RailSnapshot ready(List<ContentItem> newItems, Instant newFetchedAt, long newVersion) {
        boolean same = status == RailStatus.READY && items.equals(newItems);
        return new RailSnapshot(descriptor, RailStatus.READY, newItems, newFetchedAt, null, false, newVersion,
                same ? contentVersion : newVersion);
    }

    RailSnapshot failed(String message, long newVersion) {
        boolean same = status == RailStatus.FAILED && Objects.equals(error, message);
        return new RailSnapshot(descriptor, RailStatus.FAILED, items, fetchedAt, message, false, newVersion,
                same ? contentVersion : newVersion);
    }
}
