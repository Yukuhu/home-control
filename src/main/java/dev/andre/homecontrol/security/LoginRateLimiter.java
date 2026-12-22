package dev.andre.homecontrol.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Failed logins per client address and in total, in a sliding window. In memory; a restart resets it.
 * A password check first {@link #reserve reserves} an attempt, which counts as a failure until it
 * {@link #succeeded succeeds} or is {@link #release released}, so a parallel burst cannot run more
 * checks than the limit allows.
 */
public class LoginRateLimiter {

    /**
     * Why an address may not try for the time {@code remaining}: {@code everyone} when all addresses together failed
     * too often, so that nobody may, and otherwise its own failures.
     */
    public record Lockout(Duration remaining, boolean everyone) {

        /** The wait in whole minutes, rounded up: what a person is told. */
        public long minutes() {
            return Math.max(1, (remaining.toSeconds() + 59) / 60);
        }
    }

    private static final int MAX_TRACKED_ADDRESSES = 10_000;
    /** Sweeping every address on every call would make a flood of failures quadratic. */
    private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(1);

    private final Clock clock;
    private final int perAddress;
    private final int total;
    private final Duration window;
    private final Map<String, Deque<Instant>> failuresByAddress = new HashMap<>();
    private final Deque<Instant> allFailures = new ArrayDeque<>();
    /** When {@link #wrong} last named a lockout, of one address or of everyone. */
    private final Map<String, Instant> reportedByAddress = new HashMap<>();
    private Instant reportedForEveryone = Instant.MIN;
    private Instant lastSweep = Instant.MIN;

    public LoginRateLimiter(Clock clock, int perAddress, int total, Duration window) {
        this.clock = clock;
        this.perAddress = perAddress;
        this.total = total;
        this.window = window;
    }

    /** How long this address must wait before the next attempt, or empty if it may try now. */
    public synchronized Optional<Duration> blockedFor(String address) {
        return lockoutOf(address).map(Lockout::remaining);
    }

    /** Under the monitor. Everyone's lockout comes first: it is the one that keeps this address waiting regardless. */
    private Optional<Lockout> lockoutOf(String address) {
        Instant now = clock.instant();
        prune(now, address);
        Optional<Lockout> everyone = everyonesLockout(now);
        return everyone.isPresent() ? everyone : ownLockout(now, address);
    }

    private Optional<Lockout> everyonesLockout(Instant now) {
        return allFailures.size() < total ? Optional.empty()
                : Optional.of(new Lockout(Duration.between(now, allFailures.peekFirst().plus(window)), true));
    }

    private Optional<Lockout> ownLockout(Instant now, String address) {
        Deque<Instant> failures = failuresByAddress.get(address);
        return failures == null || failures.size() < perAddress ? Optional.empty()
                : Optional.of(new Lockout(Duration.between(now, failures.peekFirst().plus(window)), false));
    }

    /**
     * Atomically checks the limit and, if the address may try, records the attempt as a failure.
     * Returns the lockout when it may not; nothing is recorded then.
     */
    public synchronized Optional<Lockout> reserve(String address) {
        Optional<Lockout> locked = lockoutOf(address);
        if (locked.isEmpty()) {
            failed(address);
        }
        return locked;
    }

    /**
     * The password of a reserved attempt was checked and wrong, so the attempt keeps counting. Returns the lockouts
     * that hold now and were not returned within the last window: guessing that goes on for hours, one attempt for
     * each failure that expires, is worth one report per window, not one per guess.
     */
    public synchronized List<Lockout> wrong(String address) {
        Instant now = clock.instant();
        prune(now, address);
        Instant cutoff = now.minus(window);
        reportedByAddress.values().removeIf(reported -> !reported.isAfter(cutoff));
        List<Lockout> unreported = new ArrayList<>();
        ownLockout(now, address).filter(_ -> !reportedByAddress.containsKey(address)).ifPresent(lockout -> {
            reportedByAddress.put(address, now);
            unreported.add(lockout);
        });
        everyonesLockout(now).filter(_ -> !reportedForEveryone.isAfter(cutoff)).ifPresent(lockout -> {
            reportedForEveryone = now;
            unreported.add(lockout);
        });
        return unreported;
    }

    /** Takes back a reservation whose password was never checked (the check was busy, or refused before it). */
    public synchronized void release(String address) {
        Deque<Instant> failures = failuresByAddress.get(address);
        if (failures == null || failures.isEmpty()) {
            return;
        }
        allFailures.removeLastOccurrence(failures.removeLast());
        if (failures.isEmpty()) {
            failuresByAddress.remove(address);
        }
    }

    public synchronized void failed(String address) {
        Instant now = clock.instant();
        prune(now, address);
        if (failuresByAddress.size() >= MAX_TRACKED_ADDRESSES && !failuresByAddress.containsKey(address)) {
            sweep(now.minus(window));
            if (failuresByAddress.size() >= MAX_TRACKED_ADDRESSES) {
                failuresByAddress.clear(); // the global cap still bounds guessing
            }
        }
        failuresByAddress.computeIfAbsent(address, ignored -> new ArrayDeque<>()).addLast(now);
        allFailures.addLast(now);
    }

    /** Forgets every failure. Exists for the shared test context, which reuses one application for many test classes. */
    public synchronized void reset() {
        failuresByAddress.clear();
        allFailures.clear();
        reportedByAddress.clear();
        reportedForEveryone = Instant.MIN;
        lastSweep = Instant.MIN;
    }

    /** Clears the address; its last attempt (the successful reservation) also stops counting in total. */
    public synchronized void succeeded(String address) {
        reportedByAddress.remove(address);
        Deque<Instant> failures = failuresByAddress.remove(address);
        if (failures != null && !failures.isEmpty()) {
            allFailures.removeLastOccurrence(failures.peekLast());
        }
    }

    synchronized int trackedAddresses() {
        return failuresByAddress.size();
    }

    private void prune(Instant now, String address) {
        Instant cutoff = now.minus(window);
        expire(allFailures, cutoff);
        Deque<Instant> failures = failuresByAddress.get(address);
        if (failures != null) {
            expire(failures, cutoff);
            if (failures.isEmpty()) {
                failuresByAddress.remove(address);
            }
        }
        if (!now.isBefore(lastSweep.plus(SWEEP_INTERVAL))) {
            sweep(cutoff);
            lastSweep = now;
        }
    }

    private void sweep(Instant cutoff) {
        failuresByAddress.values().forEach(failures -> expire(failures, cutoff));
        failuresByAddress.values().removeIf(Deque::isEmpty);
    }

    private static void expire(Deque<Instant> failures, Instant cutoff) {
        while (!failures.isEmpty() && !failures.peekFirst().isAfter(cutoff)) {
            failures.removeFirst();
        }
    }
}
