package dev.andre.homecontrol.device;

import org.springframework.context.ApplicationEventPublisher;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The last two phases of every enrollment operation, shared by {@link Enrollment} and its collaborators: the decision
 * and the registry writes under the {@link RegistryLock}, then the {@link AfterLock} they filled once it is released.
 * A failure under the lock propagates, and nothing it left for after the lock runs.
 */
final class RegistryWork {

    private final RegistryLock lock;
    private final DeviceConnections connections;
    private final ApplicationEventPublisher events;

    RegistryWork(RegistryLock lock, DeviceConnections connections, ApplicationEventPublisher events) {
        this.lock = lock;
        this.connections = connections;
        this.events = events;
    }

    /** As {@link #call}, for an operation that decides nothing to return. */
    void run(Consumer<AfterLock> locked) {
        call(after -> {
            locked.accept(after);
            return null;
        });
    }

    /** Runs {@code locked} under the registry lock, then what it left for after it, and returns what it decided. */
    <T> T call(Function<AfterLock, T> locked) {
        AfterLock after = new AfterLock(connections, events);
        T result;
        synchronized (lock) {
            result = locked.apply(after);
        }
        after.run();
        return result;
    }
}
