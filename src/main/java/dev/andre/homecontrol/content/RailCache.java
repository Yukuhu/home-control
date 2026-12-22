package dev.andre.homecontrol.content;

import dev.andre.homecontrol.core.FailureText;
import dev.andre.homecontrol.core.content.ContentChangedEvent;
import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.Rail;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.storage.StorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Per-rail cache in front of every content source (spec §7): page loads read snapshots, a
 * scheduler refreshes them on virtual threads, and every change is published for SSE.
 */
public class RailCache implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RailCache.class);
    /** A load that takes longer is logged: the page shows old rows meanwhile, and nothing says which source is slow. */
    private static final Duration SLOW_LOAD = Duration.ofSeconds(30);

    private final ContentSources sources;
    private final RailPreferences preferences;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final ContentProperties.Rails properties;
    private final ExecutorService fetches;
    private final FetchPermits permits;
    /**
     * Starts at the clock's milliseconds times a thousand, so a restarted cache counts on from above anything the one
     * before it reached: an open dashboard keeps the versions it saw and takes only newer ones. Still below 2^53, where
     * a browser's numbers stop being exact, for another two centuries.
     */
    private final AtomicLong versions;

    /** Guarded by {@code this}; iteration order is display order. */
    private Map<String, Entry> entries = new LinkedHashMap<>();
    // Assigned in start() and only read (never read-modify-written) in stop(); the executor is thread-safe.
    @SuppressWarnings("java:S3077")
    private volatile ScheduledExecutorService ticker;
    private volatile boolean running;

    private static final class Entry {
        final RailDescriptor descriptor;
        RailSnapshot snapshot;
        Instant dueAt;
        int failures;
        boolean inFlight;
        /** A refresh was asked for while a load ran: one more load starts when it ends. */
        boolean loadAgain;

        Entry(RailDescriptor descriptor, RailSnapshot snapshot, Instant dueAt) {
            this.descriptor = descriptor;
            this.snapshot = snapshot;
            this.dueAt = dueAt;
        }
    }

    public RailCache(ContentSources sources, RailPreferences preferences, ApplicationEventPublisher events,
                     Clock clock, ContentProperties properties, ExecutorService fetches) {
        this.sources = sources;
        this.preferences = preferences;
        this.events = events;
        this.clock = clock;
        this.properties = properties.rails();
        this.fetches = fetches;
        this.permits = new FetchPermits(this.properties.maxConcurrentFetches());
        this.versions = new AtomicLong(clock.millis() * 1000);
    }

    public List<RailSnapshot> snapshots() {
        reconcile();
        startNeverLoaded(descriptor -> true);
        List<RailSnapshot> result = new ArrayList<>();
        synchronized (this) {
            entries.values().forEach(entry -> result.add(entry.snapshot));
        }
        return result;
    }

    /** Starts each rail of {@code wanted} that has not loaded yet and is not loading. */
    private void startNeverLoaded(Predicate<RailDescriptor> wanted) {
        List<Entry> toStart = new ArrayList<>();
        synchronized (this) {
            for (Entry entry : entries.values()) {
                if (wanted.test(entry.descriptor) && entry.snapshot.status() == RailStatus.LOADING && !entry.inFlight) {
                    toStart.add(entry);
                }
            }
        }
        startInTurn(toStart);
    }

    public synchronized List<RailSnapshot> peek() {
        return entries.values().stream().map(entry -> entry.snapshot).toList();
    }

    /**
     * An account changed: discard its snapshots, including results from fetches already in flight. A fetch still
     * waiting for a permit or a thread asks the source nothing.
     */
    public void invalidateSource(String sourceId) {
        invalidate(descriptor -> descriptor.sourceId().equals(sourceId));
    }

    /**
     * A source's account, or its server, changed, or whatever else makes all of its rows wrong: like
     * {@link #invalidateSource}, and then the rails it offers now are listed and loaded at once, so a device that shows
     * the rows gets them without a page read or the next tick. Every snapshot of the source is new by then, so a load a
     * reader started meanwhile is not followed by another, as one is after {@link #refresh}: nothing it read can
     * predate the change.
     */
    public void accountChanged(String sourceId) {
        replace(descriptor -> descriptor.sourceId().equals(sourceId));
    }

    /**
     * Like {@link #accountChanged}, for one rail whose rows a change made wrong, such as an edited workflow's: the
     * source's other rails keep their last good items. The rail is loaded once, also when a reader that heard it was
     * dropped starts it first.
     */
    public void railChanged(String sourceId, String railId) {
        replace(descriptor -> descriptor.sourceId().equals(sourceId) && descriptor.id().equals(railId));
    }

    /**
     * The rails a source offers changed, but not the rows of those it offered before, as when a choice of rails is
     * restored: the rails offered now are listed at once and each new one is loaded, while the others keep their rows
     * and their schedule.
     */
    public void offeringChanged(String sourceId) {
        list(descriptor -> descriptor.sourceId().equals(sourceId));
    }

    /** Drops the rails {@code changed} picks, then lists the rails offered now and starts those it picks. */
    private void replace(Predicate<RailDescriptor> changed) {
        invalidate(changed);
        list(changed);
    }

    /** Lists the rails offered now and starts each that {@code wanted} picks and that has not loaded yet. */
    private void list(Predicate<RailDescriptor> wanted) {
        reconcile();
        startNeverLoaded(wanted);
    }

    private void invalidate(Predicate<RailDescriptor> dropped) {
        List<String> keys;
        synchronized (this) {
            if (!entries.values().removeIf(entry -> dropped.test(entry.descriptor))) return;
            keys = List.copyOf(entries.keySet());
        }
        events.publishEvent(new RailsChangedEvent(keys));
    }

    public Optional<RailSnapshot> snapshot(String sourceId, String railId) {
        reconcile();
        Entry entry;
        synchronized (this) {
            entry = entries.get(sourceId + "/" + railId);
        }
        if (entry == null) {
            return Optional.empty();
        }
        boolean load;
        synchronized (this) {
            load = entry.snapshot.status() == RailStatus.LOADING && !entry.inFlight;
        }
        if (load) {
            start(entry);
        }
        synchronized (this) {
            return Optional.of(entry.snapshot);
        }
    }

    /**
     * Loads the rail now. If it is loading already, that load may have begun before whatever made the caller ask
     * (a settings change, a new pin), so one more load follows it.
     */
    public Optional<RailSnapshot> refresh(String sourceId, String railId) {
        reconcile();
        Entry entry;
        synchronized (this) {
            entry = entries.get(sourceId + "/" + railId);
        }
        if (entry == null) {
            return Optional.empty();
        }
        start(entry, true);
        synchronized (this) {
            return Optional.of(entry.snapshot);
        }
    }

    public void tick() {
        reconcile();
        Instant now = clock.instant();
        List<Entry> due = new ArrayList<>();
        synchronized (this) {
            for (Entry entry : entries.values()) {
                if (!entry.inFlight && !entry.dueAt.isAfter(now)) {
                    due.add(entry);
                }
            }
        }
        startInTurn(due);
    }

    /** Starts one rail of each source after the other, so that a source with many does not come before all the rest. */
    private void startInTurn(List<Entry> toStart) {
        Map<String, Queue<Entry>> bySource = new LinkedHashMap<>();
        toStart.forEach(entry -> bySource.computeIfAbsent(entry.descriptor.sourceId(), _ -> new ArrayDeque<>())
                .add(entry));
        while (!bySource.isEmpty()) {
            bySource.values().forEach(own -> start(own.remove()));
            bySource.values().removeIf(Queue::isEmpty);
        }
    }

    public void reconcile() {
        List<RailDescriptor> wanted = preferences.rails(sources.all());
        List<String> keys = null;
        synchronized (this) {
            Map<String, Entry> next = new LinkedHashMap<>();
            for (RailDescriptor descriptor : wanted) {
                String key = RailSnapshot.key(descriptor);
                Entry existing = entries.get(key);
                if (existing != null && existing.descriptor.equals(descriptor)) {
                    next.put(key, existing);
                } else {
                    next.computeIfAbsent(key, ignored -> new Entry(descriptor,
                            RailSnapshot.loading(descriptor, versions.incrementAndGet()), clock.instant()));
                }
            }
            if (!List.copyOf(next.keySet()).equals(List.copyOf(entries.keySet()))) {
                keys = List.copyOf(next.keySet());
            }
            entries = next;
        }
        if (keys != null) {
            events.publishEvent(new RailsChangedEvent(keys));
        }
    }

    @EventListener
    public void onPreferencesChanged(SourcePreferencesChangedEvent event) {
        reschedule();
    }

    /** A source said its rails changed (e.g. a new pin): pick up new rails and refetch the source, or its rail, now. */
    @EventListener
    public void onContentChanged(ContentChangedEvent event) {
        reconcile();
        for (RailSnapshot snapshot : peek()) {
            if (snapshot.sourceId().equals(event.sourceId())
                    && (event.railId() == null || snapshot.railId().equals(event.railId()))) {
                refresh(snapshot.sourceId(), snapshot.railId());
            }
        }
    }

    /**
     * Re-evaluates due times after preferences changed (Task 4 calls this through an event): a rail that has loaded,
     * and whose last load did not fail, is next due its source's interval after that load. A rail between failed tries
     * keeps the wait its last failure set, at most the interval then; a running load reads the interval when it ends.
     */
    public void reschedule() {
        Instant now = clock.instant();
        synchronized (this) {
            for (Entry entry : entries.values()) {
                Optional<ContentSource> source = sources.find(entry.descriptor.sourceId());
                if (source.isPresent() && entry.snapshot.fetchedAt() != null && entry.failures == 0) {
                    Instant due = entry.snapshot.fetchedAt().plus(preferences.refreshInterval(source.get()));
                    entry.dueAt = due.isBefore(now) ? now : due;
                }
            }
        }
        reconcile();
    }

    private void start(Entry entry) {
        start(entry, false);
    }

    /** Starts a load unless one runs; {@code loadAgainIfLoading} asks for one more after the running one. */
    private void start(Entry entry, boolean loadAgainIfLoading) {
        RailSnapshot marked;
        synchronized (this) {
            if (entries.get(RailSnapshot.key(entry.descriptor)) != entry) {
                return;
            }
            if (entry.inFlight) {
                entry.loadAgain |= loadAgainIfLoading;
                return;
            }
            entry.inFlight = true;
            entry.snapshot = entry.snapshot.refreshing(versions.incrementAndGet());
            marked = entry.snapshot;
        }
        events.publishEvent(new RailUpdatedEvent(marked));
        try {
            fetches.execute(() -> fetch(entry));
        } catch (RejectedExecutionException _) {
            synchronized (this) {
                entry.inFlight = false;
                entry.loadAgain = false;
            }
        }
    }

    /**
     * Whether {@code entry} was dropped or replaced while its load waited for a permit or a thread; such a load ends
     * here and asks the source nothing. Its result would be discarded, and where the rail was listed anew, its request
     * could reach the source after the new entry's load began and overtake it, as a generated workflow's later catalog
     * does.
     */
    private synchronized boolean dropped(Entry entry) {
        if (entries.get(RailSnapshot.key(entry.descriptor)) == entry) {
            return false;
        }
        entry.inFlight = false;
        entry.loadAgain = false;
        return true;
    }

    /** Whether a refresh was asked for while the load that just ended ran; answers each request once. */
    private synchronized boolean takeLoadAgain(Entry entry) {
        boolean again = entry.loadAgain;
        entry.loadAgain = false;
        return again;
    }

    private void fetch(Entry entry) {
        RailDescriptor descriptor = entry.descriptor;
        Optional<ContentSource> source = sources.find(descriptor.sourceId());
        RailSnapshot published;
        try {
            permits.acquire(descriptor.sourceId());
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            synchronized (this) {
                entry.inFlight = false;
                entry.loadAgain = false;
            }
            return;
        }
        if (dropped(entry)) {
            permits.release(descriptor.sourceId());
            return;
        }
        Instant began = clock.instant();
        boolean loaded = false;
        try {
            if (source.isEmpty()) {
                published = fail(entry, descriptor.sourceId() + " is switched off", () -> Duration.ofMinutes(15));
            } else {
                ContentSource found = source.get();
                Supplier<Duration> interval = () -> preferences.refreshInterval(found);
                try {
                    Rail rail = found.rail(descriptor.id());
                    loaded = true;
                    published = succeed(entry, rail, interval);
                } catch (ContentSourceException e) {
                    published = fail(entry, e.getMessage(), interval);
                } catch (IllegalArgumentException e) {
                    // Usually a rail the source dropped; logged, because a value the source could not read lands here too.
                    log.debug("Rail {} is not offered: {}", RailSnapshot.key(descriptor), e.toString());
                    published = fail(entry, found.displayName() + " no longer offers " + descriptor.title(), interval);
                } catch (RuntimeException e) {
                    log.warn("Rail {} failed to load", RailSnapshot.key(descriptor), e);
                    published = fail(entry, found.displayName() + " could not load " + descriptor.title(), interval);
                }
            }
        } finally {
            permits.release(descriptor.sourceId());
        }
        logIfSlow(descriptor, Duration.between(began, clock.instant()), loaded);
        if (published != null) {
            events.publishEvent(new RailUpdatedEvent(published));
        }
        if (takeLoadAgain(entry)) {
            start(entry);
        }
    }

    /** The rail's key and nothing the source said, which could hold an address or a key. */
    private static void logIfSlow(RailDescriptor descriptor, Duration took, boolean loaded) {
        if (took.compareTo(SLOW_LOAD) > 0) {
            log.info("Rail {}/{} took {} s to {}", descriptor.sourceId(), descriptor.id(), took.toSeconds(),
                    loaded ? "load" : "fail");
        }
    }

    /**
     * {@code interval} is read here, under this cache's lock, once the load has ended, so a change saved while it ran
     * sets the next refresh, as {@link #reschedule} does for the rails that have loaded and not failed since.
     */
    private RailSnapshot succeed(Entry entry, Rail rail, Supplier<Duration> interval) {
        synchronized (this) {
            entry.inFlight = false;
            if (entries.get(RailSnapshot.key(entry.descriptor)) != entry) {
                return null;
            }
            Instant fetchedAt = rail.fetchedAt() == null ? clock.instant() : rail.fetchedAt();
            entry.snapshot = entry.snapshot.ready(rail.items(), fetchedAt, versions.incrementAndGet());
            entry.failures = 0;
            entry.dueAt = clock.instant().plus(interval.get());
            return entry.snapshot;
        }
    }

    /**
     * Like {@link #succeed}, {@code interval}, the longest wait before the next try, is read once the load has ended.
     * A change saved during that wait leaves it as it is ({@link #reschedule}).
     */
    private RailSnapshot fail(Entry entry, String message, Supplier<Duration> interval) {
        synchronized (this) {
            entry.inFlight = false;
            if (entries.get(RailSnapshot.key(entry.descriptor)) != entry) {
                return null;
            }
            entry.failures++;
            long factor = 1L << Math.min(entry.failures - 1, 20);
            Duration backoff = properties.retryAfterFailure().multipliedBy(factor);
            Duration longest = interval.get();
            entry.dueAt = clock.instant().plus(backoff.compareTo(longest) < 0 ? backoff : longest);
            entry.snapshot = entry.snapshot.failed(message, versions.incrementAndGet());
            return entry.snapshot;
        }
    }

    @Override
    public void start() {
        running = true;
        if (!properties.schedulerEnabled()) {
            return;
        }
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "rail-cache-ticker");
            thread.setDaemon(true);
            return thread;
        });
        AtomicReference<String> reported = new AtomicReference<>();
        scheduler.scheduleWithFixedDelay(() -> tickOrReport(reported), 0, properties.tick().toMillis(),
                TimeUnit.MILLISECONDS);
        ticker = scheduler;
    }

    /** A failure is logged when it first happens or changes, not on every tick, until a tick succeeds again. */
    private void tickOrReport(AtomicReference<String> reported) {
        try {
            tick();
            reported.set(null);
        } catch (RuntimeException e) {
            String failure = FailureText.of(e);
            if (failure.equals(reported.getAndSet(failure))) {
                return;
            }
            if (e instanceof StorageException) {
                log.warn("The dashboard's rows cannot refresh: {}", failure);
            } else {
                log.warn("The dashboard's rows cannot refresh", e);
            }
        }
    }

    /**
     * Stops the scheduled refreshes; {@link #start()} resumes them. Loads already running finish, and page reads
     * still load rails, as with the scheduler switched off.
     */
    @Override
    public void stop() {
        running = false;
        ScheduledExecutorService scheduler = ticker;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** Ends the cache when the application closes: stops the scheduled refreshes and interrupts running loads. */
    public void close() {
        stop();
        fetches.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
