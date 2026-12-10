package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.DevicePlayback;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Verdicts and outcomes the test sets; remembers what it played where, and can hold a play until released. */
final class FakeDevicePlayback implements DevicePlayback {

    /** By item id; anything else is {@link Playable#MAYBE}. */
    final Map<String, Playable> playable = new ConcurrentHashMap<>();
    volatile Preview preview = new Preview(Playable.YES, "jellyfin-session", "Resumes in Jellyfin on the Mac", null);
    volatile Outcome outcome = new Outcome.Played("jellyfin-session");
    /** While set, every play waits for it (at most 5 s). */
    volatile CountDownLatch hold;
    /** {@code <device> <item>}, and {@code from start} when asked. */
    final List<String> played = new CopyOnWriteArrayList<>();

    @Override
    public Playable playableHere(String deviceId, ContentItem item) {
        return playable.getOrDefault(item.id(), Playable.MAYBE);
    }

    @Override
    public Preview preview(String deviceId, ContentItem item) {
        return preview;
    }

    @Override
    public Outcome play(String deviceId, ContentItem item, boolean fromStart) {
        played.add(deviceId + " " + item.id() + (fromStart ? " from start" : ""));
        CountDownLatch waitFor = hold;
        if (waitFor != null) {
            try {
                waitFor.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return outcome;
    }
}
