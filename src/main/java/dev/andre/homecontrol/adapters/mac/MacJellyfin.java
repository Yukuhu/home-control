package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.MacConnection;
import dev.andre.homecontrol.adapters.mac.protocol.MacJellyfinClient;
import dev.andre.homecontrol.adapters.mac.protocol.MacQuickConnect;
import dev.andre.homecontrol.adapters.mac.protocol.MacQuickConnectResult;
import dev.andre.homecontrol.core.content.JellyfinAccess;
import dev.andre.homecontrol.core.content.JellyfinAccess.Approval;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Home Control's Jellyfin for one connection to a Mac that listed {@code jellyfin.v1} (ADR 0011): the server at once
 * and again on every change the port reports, approvals of the Mac's Quick Connect codes, and links of the Mac's
 * Jellyfin app to the Mac. The server is sent on a thread of its own, so the web request that changed the Jellyfin
 * settings never waits for the Mac; approvals and links run on workers, never the session's loop. The limits are the
 * Mac's, which its session keeps across connections ({@link Limits}): one of each at a time and {@link #MAX_A_MINUTE}
 * a minute. A code over a limit is refused at once and an announcement dropped, never queued. A code is a secret while
 * it lasts: logs name a request by its id and the Mac, never its code.
 *
 * <p>A granted approval gives the Mac's Jellyfin app a sign-in as Home Control's Jellyfin user, so it is logged at
 * INFO whatever became of the request: also when the connection closed before the answer, or the answer was already
 * {@code unreachable}. A close does not interrupt the port's call; it ends within the time the port was given.
 */
final class MacJellyfin implements AutoCloseable {

    static final int MAX_A_MINUTE = 10;
    /** What the port gets to approve a code: under the 15 seconds the Mac waits for the answer. */
    static final Duration APPROVAL_TIME = Duration.ofSeconds(10);
    private static final String NO_ANSWER = "Jellyfin did not answer.";
    private static final String NOT_APPROVED = "Home Control could not approve the code.";
    private static final int MAX_REASON = 200;
    private static final Logger log = LoggerFactory.getLogger(MacJellyfin.class);

    private final String deviceId;
    private final String deviceName;
    private final JellyfinAccess access;
    private final MacConnection connection;
    private final Limits limits;
    private final Duration approvalTime;
    private final ExecutorService sender;
    private final ExecutorService workers;
    /** The port's approvals: a close starts no more, and lets one under way end within its time. */
    private final ExecutorService calls;
    private final Object lifecycle = new Object();
    private boolean closed; // guarded by lifecycle
    private JellyfinAccess.Subscription subscription; // guarded by lifecycle
    /** {@link JellyfinAccess.Link#ANOTHER_USER} was warned about on this connection. */
    private final AtomicBoolean warnedAnotherUser = new AtomicBoolean();

    /** {@code callThreads} makes the thread of each approval call of the port: {@link #callThreads} in production. */
    MacJellyfin(String deviceId, String deviceName, JellyfinAccess access, MacConnection connection, Limits limits,
                Duration approvalTime, ThreadFactory callThreads) {
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.access = access;
        this.connection = connection;
        this.limits = limits;
        this.approvalTime = approvalTime;
        this.sender = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("mac-jellyfin-" + deviceId).factory());
        this.workers = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("mac-jellyfin-requests-" + deviceId).factory());
        this.calls = Executors.newThreadPerTaskExecutor(callThreads);
    }

    /** A thread of its own for each of the port's approval calls of the Mac {@code deviceId}. */
    static ThreadFactory callThreads(String deviceId) {
        return Thread.ofVirtual().name("mac-jellyfin-approvals-" + deviceId).factory();
    }

    /** One kind of request from one Mac: one at a time and {@link #MAX_A_MINUTE} a minute. */
    static final class Limit {
        private final Clock clock;
        private boolean busy; // guarded by this
        private final Deque<Instant> recent = new ArrayDeque<>(); // guarded by this

        Limit(Clock clock) {
            this.clock = clock;
        }

        synchronized boolean admit() {
            Instant now = clock.instant();
            while (!recent.isEmpty() && recent.peekFirst().isBefore(now.minus(Duration.ofMinutes(1)))) {
                recent.pollFirst();
            }
            if (busy || recent.size() >= MAX_A_MINUTE) {
                return false;
            }
            busy = true;
            recent.addLast(now);
            return true;
        }

        /** Once for every request {@link #admit} let in, when it has ended. */
        synchronized void release() {
            busy = false;
        }
    }

    /**
     * A Mac's two limits, which its session keeps for its life and hands to the {@code MacJellyfin} of each connection:
     * a new connection brings no new allowance, and a slot that a call of an earlier connection holds stays taken
     * until that call ends.
     */
    record Limits(Limit approvals, Limit links) {

        Limits(Clock clock) {
            this(new Limit(clock), new Limit(clock));
        }
    }

    /** Tells the Mac the server now, and again on every change; once closed, it does nothing. */
    void start() {
        synchronized (lifecycle) {
            if (closed) {
                return;
            }
            subscription = access.subscribe(this::changed);
        }
        run(this::tell);
    }

    /**
     * Called on the thread that changed the Jellyfin settings, a web request, among other listeners: it only hands
     * over, and never throws or waits, also once this connection has gone.
     */
    private void changed() {
        run(this::tell);
    }

    /** Runs on the sender. Nothing to tell without a server: a sign-in later is a change. */
    private void tell() {
        access.endpoint().ifPresent(endpoint -> {
            try {
                connection.jellyfin(endpoint.serverUrl().toString(), endpoint.serverId(), endpoint.userId());
            } catch (IOException e) {
                log.debug("Could not tell {} Home Control's Jellyfin server: {}", deviceName, e.getMessage());
            }
        });
    }

    private void run(Runnable task) {
        try {
            sender.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.warn("Telling {} Home Control's Jellyfin server failed", deviceName, e);
                }
            });
        } catch (RejectedExecutionException _) {
            // Closed: the connection has gone.
        }
    }

    /**
     * Takes a code from the connection's listener, which may not send: a code over a limit is refused at once, and
     * every answer, a refusal included, is sent from a worker.
     */
    void take(MacQuickConnect request) {
        boolean admitted = limits.approvals().admit();
        try {
            workers.execute(() -> {
                if (admitted) {
                    approve(request);
                } else {
                    log.debug("Refused Quick Connect request {} from {}: too many", request.id(), deviceName);
                    answer(MacQuickConnectResult.refused(request.id(), MacRequests.CODE_FAILED, MacRequests.TOO_MANY));
                }
            });
        } catch (RejectedExecutionException _) {
            if (admitted) {
                limits.approvals().release(); // Closed: the connection has gone, and the Mac times out.
            }
        }
    }

    /**
     * Runs on a worker, which waits the approval time for the port's call; the call runs on a thread of its own and
     * frees the slot. With no verdict in time the answer is {@code unreachable}, and the call, which has overrun its
     * time, is interrupted. A call whose thread has not started it by then is never made: the wait frees its slot
     * instead, before it answers. A close stops the wait at once, but not the call. Every verdict that comes too late
     * to be answered is logged when it comes.
     */
    private void approve(MacQuickConnect request) {
        CompletableFuture<Approval> verdict = new CompletableFuture<>();
        // Claimed by the call as it starts, or by the wait that gives up before: whichever claims it frees the slot.
        AtomicBoolean claimed = new AtomicBoolean();
        Future<?> call;
        try {
            call = calls.submit(() -> decide(request, verdict, claimed));
        } catch (RejectedExecutionException _) {
            limits.approvals().release();
            log.debug("Dropped Quick Connect request {} from {}: the connection closed", request.id(), deviceName);
            return;
        }
        try {
            Approval approval = verdict.get(approvalTime.toNanos(), TimeUnit.NANOSECONDS);
            if (closed()) {
                unanswered(request, approval, null, Unanswered.CLOSED);
            } else {
                answer(answered(request, approval));
            }
        } catch (ExecutionException e) {
            if (closed()) {
                unanswered(request, null, e.getCause(), Unanswered.CLOSED);
            } else {
                answer(failed(request, e.getCause()));
            }
        } catch (TimeoutException _) {
            call.cancel(true);
            if (claimed.compareAndSet(false, true)) {
                limits.approvals().release();
                log.info("Quick Connect request {} from {} got no answer in time: its call to Jellyfin never started",
                        request.id(), deviceName);
            } else {
                log.info("Quick Connect request {} from {} got no answer from Jellyfin in time; Jellyfin may still "
                        + "have approved it", request.id(), deviceName);
            }
            answer(MacQuickConnectResult.refused(request.id(), "unreachable", NO_ANSWER));
            verdict.whenComplete((late, failure) -> unanswered(request, late, failure, Unanswered.LATE));
        } catch (InterruptedException _) {
            verdict.whenComplete((late, failure) -> unanswered(request, late, failure, Unanswered.CLOSED));
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs on the call's own thread, and asks Jellyfin nothing when the wait gave up before it started: the wait freed
     * the slot then. Otherwise frees the slot before the verdict can be seen, so a Mac that sends its next code on the
     * answer is not refused for this one.
     */
    private void decide(MacQuickConnect request, CompletableFuture<Approval> verdict, AtomicBoolean claimed) {
        if (!claimed.compareAndSet(false, true)) {
            return;
        }
        Approval approval = null;
        RuntimeException failure = null;
        try {
            approval = Objects.requireNonNull(access.approveQuickConnect(request.code(), approvalTime), "verdict");
        } catch (RuntimeException e) {
            failure = e;
        } finally {
            limits.approvals().release();
        }
        if (failure == null) {
            verdict.complete(approval);
        } else {
            verdict.completeExceptionally(failure);
        }
    }

    /** The answer to the port's verdict, while the Mac waits for it; a granted approval is logged at INFO. */
    private MacQuickConnectResult answered(MacQuickConnect request, Approval approval) {
        return switch (approval) {
            case Approval.Approved _ -> {
                log.info("Approved the code of Quick Connect request {} from {}", request.id(), deviceName);
                yield MacQuickConnectResult.approved(request.id());
            }
            case Approval.Refused(var why, String reason) -> {
                log.debug("Jellyfin did not approve the code of Quick Connect request {} from {}: {}",
                        request.id(), deviceName, reason);
                yield MacQuickConnectResult.refused(request.id(), reasonCode(why), reason(reason));
            }
        };
    }

    /** Why the port's verdict is not the Mac's answer. */
    private enum Unanswered { CLOSED, LATE }

    /**
     * A verdict the Mac gets no answer with: Jellyfin granted or refused it all the same. A grant is logged at INFO, as
     * every grant is; a refusal and a failure at DEBUG, by the exception's class alone.
     */
    private void unanswered(MacQuickConnect request, Approval approval, Throwable failure, Unanswered why) {
        if (approval instanceof Approval.Approved) {
            if (why == Unanswered.CLOSED) {
                log.info("Approved the code of Quick Connect request {} from {} after its connection closed: the Mac "
                        + "got no answer", request.id(), deviceName);
            } else {
                log.info("Approved the code of Quick Connect request {} from {} after it was answered unreachable",
                        request.id(), deviceName);
            }
            return;
        }
        String verdict;
        if (approval instanceof Approval.Refused(_, String reason)) {
            verdict = "Jellyfin did not approve it: " + reason;
        } else {
            verdict = "approving it failed with " + (failure == null ? "no verdict" : failure.getClass().getName());
        }
        if (why == Unanswered.CLOSED) {
            log.debug("Dropped Quick Connect request {} from {}: the connection closed; {}", request.id(), deviceName,
                    verdict);
        } else {
            log.debug("Quick Connect request {} from {} was answered unreachable; {}", request.id(), deviceName,
                    verdict);
        }
    }

    /** Names only the exception's class: a library's message may repeat the call it failed on, code included. */
    private MacQuickConnectResult failed(MacQuickConnect request, Throwable e) {
        log.warn("Approving Quick Connect request {} from {} failed with {}", request.id(), deviceName,
                e.getClass().getName());
        return MacQuickConnectResult.refused(request.id(), MacRequests.CODE_FAILED, NOT_APPROVED);
    }

    private void answer(MacQuickConnectResult result) {
        try {
            connection.quickConnectResult(result);
        } catch (IOException e) {
            log.debug("Could not answer Quick Connect request {} from {}: {}", result.id(), deviceName,
                    e.getMessage());
        }
    }

    /** Takes the Mac's Jellyfin app from the connection's listener; one over a limit is dropped, as nothing answers. */
    void take(MacJellyfinClient client) {
        if (!limits.links().admit()) {
            log.debug("Dropped {}'s report of its Jellyfin app: too many", deviceName);
            return;
        }
        try {
            workers.execute(() -> link(client));
        } catch (RejectedExecutionException _) {
            limits.links().release(); // Closed: the connection has gone.
        }
    }

    /**
     * Frees the slot before logging, as an approval's call does before its verdict is seen. A link that fails once the
     * connection has closed was dropped with it: the close interrupts the worker, and Setup's settings file is written
     * through an interruptible channel.
     */
    private void link(MacJellyfinClient client) {
        JellyfinAccess.Link link;
        try {
            link = access.linkClient(deviceId, client.deviceId(), client.userId());
        } catch (RuntimeException e) {
            if (closed()) {
                log.debug("Dropped {}'s report of its Jellyfin app: the connection closed", deviceName);
            } else {
                log.warn("Linking {}'s Jellyfin app failed", deviceName, e);
            }
            return;
        } finally {
            limits.links().release();
        }
        switch (link) {
            case LINKED -> log.info("Linked the Jellyfin app {} to {}", client.deviceId(), deviceName);
            case UNCHANGED -> log.debug("The Jellyfin app {} was already linked to {}", client.deviceId(), deviceName);
            case NOT_SIGNED_IN -> log.debug("Did not link {}'s Jellyfin app: Home Control is not signed in to Jellyfin",
                    deviceName);
            case ANOTHER_USER -> {
                if (warnedAnotherUser.compareAndSet(false, true)) {
                    log.warn("{}'s Jellyfin app is signed in as another Jellyfin user than Home Control's, so Home "
                            + "Control does not play there. Sign out of Jellyfin on the Mac: Home Control then "
                            + "approves its sign-in as its own user.", deviceName);
                } else {
                    log.debug("{}'s Jellyfin app is still signed in as another user", deviceName);
                }
            }
        }
    }

    private boolean closed() {
        synchronized (lifecycle) {
            return closed;
        }
    }

    private static String reasonCode(JellyfinAccess.Refusal why) {
        return switch (why) {
            case NOT_SIGNED_IN -> "notSignedIn";
            case UNREACHABLE -> "unreachable";
            case EXPIRED -> "expired";
            case APPROVAL_UNSUPPORTED -> "approvalUnsupported";
            case FAILED -> MacRequests.CODE_FAILED;
        };
    }

    private static String reason(String text) {
        return text == null || text.isBlank() ? null : MacFeedWire.cut(text, MAX_REASON);
    }

    /**
     * Stops listening first, then the sender and the workers, and starts no more calls of the port; a code under way
     * gets no answer. Marked closed before any worker is interrupted, so a worker that fails or returns because of the
     * interrupt sees why. A call of the port under way is not interrupted: it ends within its time, its verdict is
     * logged then, and it frees its slot of the Mac's limit. Returns at once: the session's loop calls it.
     */
    @Override
    public void close() {
        JellyfinAccess.Subscription listening;
        synchronized (lifecycle) {
            closed = true;
            listening = subscription;
            subscription = null;
        }
        if (listening != null) {
            listening.close();
        }
        sender.shutdownNow();
        workers.shutdownNow();
        calls.shutdown();
    }
}
