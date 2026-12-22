package dev.andre.homecontrol.adapters.support;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.andre.homecontrol.adapters.support.Reconnector.Outcome.CONNECTED;
import static dev.andre.homecontrol.adapters.support.Reconnector.Outcome.PENDING;
import static dev.andre.homecontrol.adapters.support.Reconnector.Outcome.RETRY;
import static dev.andre.homecontrol.adapters.support.Reconnector.Outcome.STOP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ReconnectorTest {

    private final SessionLoop loop = new SessionLoop("reconnector-test");
    private final List<Long> attempts = new CopyOnWriteArrayList<>();
    private final Deque<Object> script = new ConcurrentLinkedDeque<>();

    @AfterEach
    void tearDown() {
        loop.close();
    }

    /** Each attempt takes the next scripted answer (an outcome, or an exception to throw); CONNECTED once it runs out. */
    private Reconnector reconnector(Duration initial, Duration max, Object... answers) {
        return reconnector(new Backoff(initial, max), answers);
    }

    private Reconnector reconnector(Backoff backoff, Object... answers) {
        script.addAll(List.of(answers));
        return new Reconnector(loop, backoff, () -> {
            attempts.add(System.nanoTime());
            Object next = script.poll();
            if (next instanceof RuntimeException failure) {
                throw failure;
            }
            return next == null ? CONNECTED : (Reconnector.Outcome) next;
        });
    }

    private long gapMillis(int from) {
        return (attempts.get(from + 1) - attempts.get(from)) / 1_000_000;
    }

    /**
     * How long a loss, reported on the loop as sessions do, waits for the next attempt: half of what the backoff says
     * after it, because it doubles with every use.
     */
    private Duration waitAfterALoss(Reconnector reconnector, Backoff backoff) throws Exception {
        CompletableFuture<Duration> following = new CompletableFuture<>();
        loop.execute(() -> {
            reconnector.lost();
            following.complete(backoff.next());
        });
        return following.get(5, TimeUnit.SECONDS).dividedBy(2);
    }

    @Test
    void theFirstAttemptRunsAtOnce() {
        reconnector(Duration.ofSeconds(10), Duration.ofSeconds(10)).start();

        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);
    }

    @Test
    void aRetryWaitsTheGrowingBackoffUntilConnected() {
        reconnector(Duration.ofMillis(100), Duration.ofMillis(400), RETRY, RETRY, RETRY).start();

        await().atMost(Duration.ofSeconds(3)).until(() -> attempts.size() == 4);
        assertThat(gapMillis(0)).isGreaterThanOrEqualTo(90);
        assertThat(gapMillis(1)).isGreaterThanOrEqualTo(180);
        assertThat(gapMillis(2)).isGreaterThanOrEqualTo(360);
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 4);
    }

    @Test
    void connectedResetsTheBackoffForTheNextLoss() throws Exception {
        Backoff backoff = new Backoff(Duration.ofMillis(100), Duration.ofSeconds(10));
        Reconnector reconnector = reconnector(backoff, RETRY, RETRY, RETRY);
        reconnector.start();
        await().atMost(Duration.ofSeconds(3)).until(() -> attempts.size() == 4);

        // Without the reset after the fourth attempt connected, it would be 800 ms.
        assertThat(waitAfterALoss(reconnector, backoff)).isEqualTo(Duration.ofMillis(100));
        await().atMost(Duration.ofSeconds(3)).until(() -> attempts.size() == 5);
    }

    @Test
    void aWaitAskedForWhileAnAttemptRunsOutlastsThatAttemptsRetry() throws InterruptedException {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Reconnector reconnector = new Reconnector(loop, new Backoff(Duration.ofMillis(100), Duration.ofSeconds(10)), () -> {
            attempts.add(System.nanoTime());
            if (attempts.size() == 1) {
                running.countDown();
                awaitUninterruptibly(release);
                return RETRY;
            }
            return CONNECTED;
        });
        reconnector.start();
        assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();

        // A TV woken while the attempt runs: it should be tried once its wake grace is over, not a backoff later.
        long woken = System.nanoTime();
        reconnector.retryIn(Duration.ofMillis(600));
        release.countDown();

        await().atMost(Duration.ofSeconds(3)).until(() -> attempts.size() == 2);
        assertThat((attempts.get(1) - woken) / 1_000_000).isGreaterThanOrEqualTo(550);
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException _) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aFailedAttemptIsLoggedWithTheLoopsName(CapturedOutput output) {
        reconnector(Duration.ofSeconds(10), Duration.ofSeconds(10), new IllegalStateException("adapter bug")).start();

        await().atMost(Duration.ofSeconds(2)).until(() -> output.getOut().contains("adapter bug"));
        assertThat(output.getOut()).contains("reconnector-test: a connection attempt failed unexpectedly");
    }

    @Test
    void aPendingAttemptWaitsForTheSessionToReport() {
        Reconnector reconnector = reconnector(Duration.ofMillis(100), Duration.ofSeconds(10), PENDING);
        reconnector.start();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);
        await().during(Duration.ofMillis(400)).atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 1);

        reconnector.lost();

        await().atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 2);
    }

    @Test
    void stopEndsTheAttempts() {
        Reconnector reconnector = reconnector(Duration.ofMillis(50), Duration.ofMillis(50), STOP);
        reconnector.start();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);

        reconnector.lost();
        reconnector.reconnectNow();
        reconnector.retryIn(Duration.ofMillis(10));

        await().during(Duration.ofMillis(400)).atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 1);
    }

    @Test
    void reconnectNowSkipsTheBackoff() {
        Reconnector reconnector = reconnector(Duration.ofSeconds(10), Duration.ofSeconds(10), RETRY);
        reconnector.start();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);

        reconnector.reconnectNow();

        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 2);
    }

    @Test
    void retryInWaitsTheGivenTimeInsteadOfTheBackoff() {
        Reconnector reconnector = reconnector(Duration.ofSeconds(10), Duration.ofSeconds(10), RETRY);
        reconnector.start();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);

        reconnector.retryIn(Duration.ofMillis(50));

        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 2);
    }

    @Test
    void aLossWithAWaitIsTriedAfterThatWaitInsteadOfTheBackoff() {
        Reconnector reconnector = reconnector(Duration.ofMillis(10), Duration.ofMillis(10), PENDING);
        reconnector.start();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);

        reconnector.lost(Duration.ofMillis(500));

        await().atMost(Duration.ofSeconds(3)).until(() -> attempts.size() == 2);
        assertThat(gapMillis(0)).isGreaterThanOrEqualTo(490);
    }

    /** An attempt that came before its time and connected: what is left of the wait says nothing about later losses. */
    @Test
    void aWaitEndsWhenTheSessionConnects() {
        Reconnector reconnector = reconnector(Duration.ofMillis(300), Duration.ofMillis(300), RETRY, PENDING, RETRY);
        reconnector.start();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);
        reconnector.retryIn(Duration.ofHours(1));
        reconnector.reconnectNow();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 2);

        loop.execute(reconnector::connected);
        loop.execute(reconnector::lost);

        await().atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 4);
    }

    @Test
    void aConnectThatThrowsIsRetried() {
        reconnector(Duration.ofMillis(50), Duration.ofMillis(50), new IllegalStateException("a bug")).start();

        await().atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 2);
    }

    @Test
    void nothingIsAttemptedAfterTheLoopCloses() {
        reconnector(Duration.ofMillis(50), Duration.ofMillis(50), RETRY, RETRY, RETRY).start();
        await().atMost(Duration.ofSeconds(1)).until(() -> !attempts.isEmpty());

        loop.close();
        int atClose = attempts.size();

        await().during(Duration.ofMillis(400)).atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == atClose);
    }

    @Test
    void whileConnectedReconnectNowAndRetryInAttemptNothing() {
        Reconnector reconnector = reconnector(Duration.ofMillis(50), Duration.ofMillis(50));
        reconnector.start();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);

        reconnector.reconnectNow();
        reconnector.retryIn(Duration.ofMillis(10));

        await().during(Duration.ofMillis(400)).atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 1);
    }

    @Test
    void whileAnAttemptWaitsReconnectNowAndRetryInAttemptNothing() {
        Reconnector reconnector = reconnector(Duration.ofMillis(50), Duration.ofMillis(50), PENDING);
        reconnector.start();
        await().atMost(Duration.ofSeconds(1)).until(() -> attempts.size() == 1);

        reconnector.reconnectNow();
        reconnector.retryIn(Duration.ofMillis(10));

        await().during(Duration.ofMillis(400)).atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 1);
    }

    @Test
    void aPendingAttemptThatConnectsResetsTheBackoffForTheNextLoss() throws Exception {
        Backoff backoff = new Backoff(Duration.ofMillis(100), Duration.ofSeconds(10));
        Reconnector reconnector = reconnector(backoff, RETRY, RETRY, RETRY, PENDING);
        reconnector.start();
        await().atMost(Duration.ofSeconds(3)).until(() -> attempts.size() == 4);

        reconnector.connected();
        reconnector.reconnectNow();
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> attempts.size() == 4);

        // Three retries grew the backoff to 800 ms.
        assertThat(waitAfterALoss(reconnector, backoff)).isEqualTo(Duration.ofMillis(100));
        await().atMost(Duration.ofSeconds(3)).until(() -> attempts.size() == 5);
    }
}
