package dev.andre.homecontrol.sources.youtube;

import dev.andre.homecontrol.storage.JsonFileSourceSettings;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * sources.json, where a test can make another change right after the next read of a section, which is between the
 * read and the write of a change that reads first. That change runs on another thread, and the read returns once the
 * thread has ended or waits for a lock: a change made without the lock the reader holds lands in between.
 */
final class InterleavedSourceSettings extends JsonFileSourceSettings {

    private static final Duration LONGEST = Duration.ofSeconds(5);

    private final AtomicReference<Runnable> afterNextRead = new AtomicReference<>();
    private final AtomicReference<Thread> other = new AtomicReference<>();

    InterleavedSourceSettings(Path path) {
        super(path);
    }

    /**
     * Runs {@code change} on another thread and returns that thread once it has ended or waits for a lock, so a test
     * can make a change at any point of another, such as inside a mock's answer.
     */
    static Thread interleave(Runnable change) {
        Thread thread = Thread.ofPlatform().name("interleaved-change").start(change);
        Instant deadline = Instant.now().plus(LONGEST);
        while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED && Instant.now().isBefore(deadline)) {
            Thread.onSpinWait();
        }
        return thread;
    }

    /** Waits for {@code thread}, started by {@link #interleave}, to end. */
    static void await(Thread thread) throws InterruptedException {
        thread.join(LONGEST);
    }

    void afterNextRead(Runnable change) {
        afterNextRead.set(change);
    }

    /** Waits for the change made after the read to end. */
    void awaitOther() throws InterruptedException {
        Thread thread = other.get();
        if (thread != null) {
            await(thread);
        }
    }

    @Override
    public <T> Optional<T> get(String sourceId, Class<T> type,
                               Function<Map<String, String>, Optional<T>> fromVersionOne) {
        Optional<T> read = super.get(sourceId, type, fromVersionOne);
        Runnable change = afterNextRead.getAndSet(null);
        if (change != null) {
            other.set(interleave(change));
        }
        return read;
    }
}
