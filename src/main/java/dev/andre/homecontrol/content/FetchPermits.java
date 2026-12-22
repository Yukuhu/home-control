package dev.andre.homecontrol.content;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Room for the loads that run at once, of which one source takes at most half: a server that is up but slow holds each
 * load of its rails until the source gives up, up to a minute, and would otherwise keep every other source waiting for
 * it. Loads wait for their source's own room first, so those of a slow source do not queue in front of the others.
 */
final class FetchPermits {

    private final int perSource;
    private final Semaphore all;
    private final Map<String, Semaphore> bySource = new ConcurrentHashMap<>();

    FetchPermits(int atOnce) {
        this.perSource = Math.max(1, atOnce / 2);
        this.all = new Semaphore(atOnce, true);
    }

    void acquire(String sourceId) throws InterruptedException {
        Semaphore own = of(sourceId);
        own.acquire();
        try {
            all.acquire();
        } catch (InterruptedException e) {
            own.release();
            throw e;
        }
    }

    void release(String sourceId) {
        all.release();
        of(sourceId).release();
    }

    private Semaphore of(String sourceId) {
        return bySource.computeIfAbsent(sourceId, _ -> new Semaphore(perSource, true));
    }
}
