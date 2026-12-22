package dev.andre.homecontrol.adapters.support;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ReconnectingPollerTest {

    private final List<ReconnectingPoller> pollers = new CopyOnWriteArrayList<>();

    @AfterEach
    void closeAll() {
        pollers.forEach(ReconnectingPoller::close);
    }

    /** A scriptable link recording when each callback ran. */
    private static final class ScriptedLink implements ReconnectingPoller.Link {
        final List<Long> connects = new CopyOnWriteArrayList<>();
        final List<Long> polls = new CopyOnWriteArrayList<>();
        final List<Exception> disconnects = new CopyOnWriteArrayList<>();
        final AtomicInteger connectFailures = new AtomicInteger();
        final AtomicInteger pollIoFailures = new AtomicInteger();
        volatile RuntimeException everyPollBug;
        volatile Duration pollDelay = Duration.ofMillis(50);
        /** While it is above zero a poll does not end, whoever interrupts it. */
        final CountDownLatch heldPolls;

        ScriptedLink() {
            this(0);
        }

        ScriptedLink(int holds) {
            heldPolls = new CountDownLatch(holds);
        }

        @Override
        public void connect() throws IOException {
            connects.add(System.nanoTime());
            if (connectFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new IOException("refused");
            }
        }

        @Override
        public void poll() throws IOException {
            polls.add(System.nanoTime());
            awaitIgnoringInterrupts(heldPolls);
            if (pollIoFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new IOException("gone");
            }
            if (everyPollBug != null) {
                throw everyPollBug;
            }
        }

        @Override
        public Duration nextPollDelay() {
            return pollDelay;
        }

        @Override
        public void disconnected(Exception cause) {
            disconnects.add(cause);
        }
    }

    private ReconnectingPoller poller(ScriptedLink link, Duration initial, Duration max) {
        ReconnectingPoller poller = new ReconnectingPoller("test", initial, max, link);
        pollers.add(poller);
        poller.start();
        return poller;
    }

    private ReconnectingPoller poller(ScriptedLink link) {
        return poller(link, Duration.ofMillis(100), Duration.ofMillis(400));
    }

    @Test
    void connectsThenPollsAtTheDelayTheLinkAsks() {
        ScriptedLink link = new ScriptedLink();
        ReconnectingPoller poller = poller(link);

        await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> {
            assertThat(link.connects).hasSize(1);
            assertThat(link.polls).hasSizeGreaterThanOrEqualTo(3);
            assertThat(poller.connected()).isTrue();
        });
    }

    @Test
    void aFailedConnectIsRetriedWithDoublingBackoff() {
        ScriptedLink link = new ScriptedLink();
        link.connectFailures.set(3);
        ReconnectingPoller poller = poller(link);

        await().atMost(Duration.ofSeconds(3)).until(poller::connected);

        assertThat(link.disconnects).hasSize(3);
        assertThat(link.connects).hasSize(4);
        long[] minimumGaps = {90, 180, 360};
        for (int i = 0; i < minimumGaps.length; i++) {
            long gapMillis = (link.connects.get(i + 1) - link.connects.get(i)) / 1_000_000;
            assertThat(gapMillis).isGreaterThanOrEqualTo(minimumGaps[i]);
        }
    }

    @Test
    void anIoFailureWhilePollingReconnects() {
        ScriptedLink link = new ScriptedLink();
        link.pollIoFailures.set(1);
        poller(link);

        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            assertThat(link.disconnects).hasSize(1);
            assertThat(link.connects).hasSize(2);
            assertThat(link.polls).hasSizeGreaterThanOrEqualTo(3);
        });
    }

    @Test
    void runtimeFailuresWhilePollingKeepPolling() {
        ScriptedLink link = new ScriptedLink();
        link.everyPollBug = new IllegalStateException("unexpected answer");
        poller(link);

        await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> assertThat(link.polls).hasSizeGreaterThanOrEqualTo(3));
        assertThat(link.disconnects).isEmpty();
    }

    @Test
    void reconnectNowSkipsTheBackoff() {
        ScriptedLink link = new ScriptedLink();
        link.connectFailures.set(1);
        ReconnectingPoller poller = poller(link, Duration.ofSeconds(10), Duration.ofSeconds(60));
        await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> assertThat(link.disconnects).hasSize(1));

        poller.reconnectNow();

        await().atMost(Duration.ofSeconds(1)).until(poller::connected);
    }

    @Test
    void pollNowPollsAtOnce() {
        ScriptedLink link = new ScriptedLink();
        link.pollDelay = Duration.ofSeconds(10);
        ReconnectingPoller poller = poller(link);
        await().atMost(Duration.ofSeconds(1)).until(poller::connected);
        assertThat(link.polls).isEmpty();

        poller.pollNow();
        await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> assertThat(link.polls).hasSize(1));
        poller.pollNow();
        await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> assertThat(link.polls).hasSize(2));
    }

    /** A poll that runs when the poller closes ends as it would have; neither a poll nor a reconnect follows it. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void closeStopsEverything(int failures) {
        ScriptedLink link = new ScriptedLink(1);
        link.pollIoFailures.set(failures);
        ReconnectingPoller poller = poller(link);
        await().atMost(Duration.ofSeconds(5)).until(() -> link.polls.size() == 1);

        poller.close();
        link.heldPolls.countDown();

        await().atMost(Duration.ofSeconds(5)).until(() -> link.disconnects.size() == failures);
        await().during(Duration.ofMillis(550)).atMost(Duration.ofSeconds(5))
                .until(() -> link.polls.size() == 1 && link.connects.size() == 1);
        assertThat(poller.connected()).isFalse();
    }

    @Test
    void closeDropsThePollThatWaits() {
        ScriptedLink link = new ScriptedLink();
        link.pollDelay = Duration.ofMillis(100);
        ReconnectingPoller poller = poller(link);
        await().atMost(Duration.ofSeconds(5)).until(poller::connected);

        poller.close();
        int atClose = link.polls.size();

        await().during(Duration.ofMillis(550)).atMost(Duration.ofSeconds(5)).until(() -> link.polls.size() == atClose);
    }

    /** A step that had already finished when close() interrupted the loop: it goes on as if nothing happened. */
    @SuppressWarnings("java:S2142") // swallowing the interrupt is the point: it models a step that no longer sees it
    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        while (true) {
            try {
                latch.await();
                return;
            } catch (InterruptedException _) {
                // keep waiting
            }
        }
    }
}
