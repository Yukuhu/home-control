package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.core.content.JellyfinAccess;

import java.io.UncheckedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The server, verdicts and link results the test sets, and changes it announces itself; remembers the codes it was
 * asked to approve and the apps it linked, and can hold an approval or a link until released.
 */
final class FakeJellyfinAccess implements JellyfinAccess {

    volatile Optional<Endpoint> endpoint = Optional.empty();
    volatile Approval approval = new Approval.Approved();
    volatile Link link = Link.LINKED;
    /**
     * While set, every approval waits for it with no time limit, so only the test's release or an interrupt ends the
     * wait; {@link #releaseHolds} after every test releases one the test left set.
     */
    volatile CountDownLatch hold;
    /** An approval was interrupted while it waited for {@link #hold}. */
    volatile boolean interrupted;
    /** What the last approval was given to finish in. */
    volatile Duration within;
    /** While set, every approval throws it once it has stopped waiting for {@link #hold}. */
    volatile RuntimeException failure;
    /**
     * While set, every link waits for it as {@link #hold} makes an approval wait; interrupted, it fails as Setup's
     * settings file does.
     */
    volatile CountDownLatch linkHold;
    /** A link was interrupted while it waited for {@link #linkHold}. */
    volatile boolean linkInterrupted;
    /** The codes it was asked to approve, in order. */
    final List<String> approved = new CopyOnWriteArrayList<>();
    /** {@code <device> <app> <user>}, for every link asked for, whatever {@link #link} answered. */
    final List<String> linked = new CopyOnWriteArrayList<>();
    /** Every listener ever subscribed, closed ones included: a loop over a copy may still call one that let go. */
    final List<Runnable> everSubscribed = new CopyOnWriteArrayList<>();
    private final List<Runnable> subscribers = new CopyOnWriteArrayList<>();
    private final AtomicInteger endpointReads = new AtomicInteger();

    /** Releases {@link #hold} and {@link #linkHold}, whichever are set, so that nothing they hold outlives a test. */
    void releaseHolds() {
        for (CountDownLatch waitFor : new CountDownLatch[] {hold, linkHold}) {
            if (waitFor != null) {
                waitFor.countDown();
            }
        }
    }

    /** Tells every subscriber, on the test's thread, as Setup's connect and disconnect do on theirs. */
    void changed() {
        subscribers.forEach(Runnable::run);
    }

    int subscribers() {
        return subscribers.size();
    }

    /** How often the endpoint was read: once a change's read is done, whatever it sends is already on its way. */
    int endpointReads() {
        return endpointReads.get();
    }

    /** The source of the Jellyfin tiles the tests show. */
    @Override
    public String sourceId() {
        return "jellyfin";
    }

    /** Counts after reading: a test that sees the count and sets another endpoint cannot change what was read. */
    @Override
    public Optional<Endpoint> endpoint() {
        Optional<Endpoint> read = endpoint;
        endpointReads.incrementAndGet();
        return read;
    }

    @Override
    public Approval approveQuickConnect(String code, Duration within) {
        approved.add(code);
        this.within = within;
        CountDownLatch waitFor = hold;
        if (waitFor != null) {
            try {
                waitFor.await();
            } catch (InterruptedException e) {
                interrupted = true;
                Thread.currentThread().interrupt();
            }
        }
        RuntimeException fails = failure;
        if (fails != null) {
            throw fails;
        }
        return approval;
    }

    @Override
    public Link linkClient(String deviceId, String jellyfinDeviceId, String userId) {
        linked.add(deviceId + " " + jellyfinDeviceId + " " + userId);
        CountDownLatch waitFor = linkHold;
        if (waitFor != null) {
            try {
                waitFor.await();
            } catch (InterruptedException e) {
                linkInterrupted = true;
                Thread.currentThread().interrupt();
                // An interrupted FileChannel write: the settings file wraps it in an unchecked exception.
                throw new UncheckedIOException(new ClosedByInterruptException());
            }
        }
        return link;
    }

    @Override
    public Subscription subscribe(Runnable listener) {
        subscribers.add(listener);
        everSubscribed.add(listener);
        return () -> subscribers.remove(listener);
    }
}
