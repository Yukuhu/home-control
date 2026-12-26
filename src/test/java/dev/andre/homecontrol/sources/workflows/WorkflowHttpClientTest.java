package dev.andre.homecontrol.sources.workflows;

import dev.andre.homecontrol.sources.http.OutboundAddressPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static dev.andre.homecontrol.sources.workflows.WorkflowHttpClient.Slots;
import static org.assertj.core.api.Assertions.*;

@Timeout(15)
class WorkflowHttpClientTest {
    /** Longer than a test may take. */
    private static final Duration NEVER = Duration.ofMinutes(5);

    private static WorkflowHttpClient client(Duration timeout) {
        return client(timeout, host -> new InetAddress[]{InetAddress.ofLiteral("127.0.0.1")});
    }

    private static WorkflowHttpClient client(Duration timeout, int permits) {
        return new WorkflowHttpClient(new WorkflowProperties(true, true, Duration.ofSeconds(1), timeout, permits, 2_097_152, 3),
                new OutboundAddressPolicy(true, host -> new InetAddress[]{InetAddress.ofLiteral("127.0.0.1")}));
    }

    private static long in(Duration wait) { return System.nanoTime() + wait.toNanos(); }

    /** What a test does within a time that has to run out. */
    @FunctionalInterface
    private interface Attempt {
        /** False when the time was up, or nearly, before what the test is about had begun. */
        boolean within(Duration time) throws Exception;
    }

    /** Tries again with twice the time while it was too short, so that a slow machine only makes the test longer. */
    private static void withEnoughTime(Duration first, Attempt attempt) throws Exception {
        for (var time = first; !attempt.within(time); time = time.multipliedBy(2)) {
            assertThat(time).as("a time that was still too short").isLessThan(Duration.ofSeconds(4));
        }
    }

    @Test void aFetchWithADeadlineWaitsForAFreeSlot() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(5), 1)) {
            server.block("/slow", false, entered, release);
            server.respond("/next", 200, "{}");
            var first = CompletableFuture.supplyAsync(() -> client.fetch(request(server.url("/slow"))),
                    Executors.newVirtualThreadPerTaskExecutor());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            var second = CompletableFuture.supplyAsync(() -> client.fetch(request(server.url("/next")), Slots.SHARED, in(Duration.ofSeconds(3))),
                    Executors.newVirtualThreadPerTaskExecutor());
            release.countDown();
            assertThat(second.get(3, TimeUnit.SECONDS)).asString().isEqualTo("{}");
            assertThat(first.get(3, TimeUnit.SECONDS)).isNotNull();
        } finally { release.countDown(); }
    }

    @Test void aFetchWithADeadlineReportsBusyWhenNoSlotFreesInTime() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(5), 1)) {
            server.block("/slow", false, entered, release);
            server.respond("/next", 200, "{}");
            var slowRequest = request(server.url("/slow"));
            CompletableFuture.runAsync(() -> client.fetch(slowRequest), Executors.newVirtualThreadPerTaskExecutor());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            var next = request(server.url("/next"));
            withEnoughTime(Duration.ofMillis(200), time -> {
                long deadline = in(time);
                var asked = new AtomicLong();
                var failure = catchThrowable(() -> {
                    asked.set(System.nanoTime());
                    client.fetch(next, Slots.SHARED, deadline);
                });
                long answered = System.nanoTime();
                assertThat(failure).isInstanceOf(WorkflowException.class).hasMessageContaining("busy");
                assertThat(answered - deadline).as("it waited until the deadline").isNotNegative();
                // When it asked late, one that does not wait at all may end after the deadline too.
                return deadline - asked.get() > time.toNanos() / 2;
            });
            assertThat(server.count("/next")).isZero();
        } finally { release.countDown(); }
    }

    @Test void aRunDeadlineEarlierThanTheCallTimeoutEndsTheFetch() throws Exception {
        withEnoughTime(Duration.ofMillis(300), time -> {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            // The call's own timeout never comes, so only the run's deadline can end it.
            try (var server = new FakeWorkflowServer(); var client = client(NEVER, 2)) {
                server.block("/slow", true, entered, release);
                var slow = request(server.url("/slow"));
                var deadline = in(time);
                var failure = catchThrowable(() -> client.fetch(slow, Slots.SHARED, deadline));
                if (entered.getCount() > 0) return false;
                assertThat(failure).isInstanceOf(WorkflowException.class).hasMessageContaining("timed out");
                return true;
            } finally { release.countDown(); }
        });
    }

    /** One slot for Plays and one for everything else. */
    private static WorkflowHttpClient oneSlotEach() {
        return new WorkflowHttpClient(new WorkflowProperties(true, true, Duration.ofSeconds(1), Duration.ofSeconds(30),
                1, 1, 2_097_152, 3, Duration.ofSeconds(20), Duration.ofSeconds(60)),
                new OutboundAddressPolicy(true, InetAddress::getAllByName));
    }

    @ParameterizedTest @EnumSource(Slots.class)
    void playsAndEverythingElseNeverWaitForEachOther(Slots taken) throws Exception {
        Slots free = taken == Slots.PLAY ? Slots.SHARED : Slots.PLAY;
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var server = new FakeWorkflowServer(); var client = oneSlotEach()) {
            server.block("/slow", true, entered, release);
            server.respond("/next", 200, "{}");
            var slow = request(server.url("/slow"));
            CompletableFuture.runAsync(() -> client.fetch(slow, taken, in(Duration.ofSeconds(30))),
                    Executors.newVirtualThreadPerTaskExecutor());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

            assertThat(client.fetch(request(server.url("/next")), free, in(Duration.ofSeconds(3)))).asString().isEqualTo("{}");
            var media = server.url("/next");
            var deadline = in(Duration.ofSeconds(3));
            assertThatCode(() -> client.checkMedia(media, free, deadline)).doesNotThrowAnyException();
        } finally { release.countDown(); }
    }

    @Test void aPlayThatFindsNoFreeSlotIsBusyAtOnceHoweverLongItMayTake() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var server = new FakeWorkflowServer(); var client = oneSlotEach()) {
            server.block("/slow", true, entered, release);
            server.respond("/next", 200, "{}");
            var slow = request(server.url("/slow"));
            CompletableFuture.runAsync(() -> client.fetch(slow, Slots.PLAY, in(Duration.ofSeconds(30))),
                    Executors.newVirtualThreadPerTaskExecutor());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            var next = request(server.url("/next"));
            var media = server.url("/next");
            long deadline = in(NEVER);

            // Neither waits for the slot: that wait would outlast the test.
            assertThatThrownBy(() -> client.fetch(next, Slots.PLAY, deadline)).hasMessage("Fetch JSON: busy; try again later");
            assertThatThrownBy(() -> client.checkMedia(media, Slots.PLAY, deadline))
                    .hasMessage("Build media URL: busy; try again later");

            assertThat(server.count("/next")).isZero();
        } finally { release.countDown(); }
    }

    private static WorkflowHttpClient client(Duration timeout, OutboundAddressPolicy.Resolver resolver) {
        return new WorkflowHttpClient(new WorkflowProperties(true, true, Duration.ofSeconds(1), timeout, 4, 2_097_152, 3),
                new OutboundAddressPolicy(true, resolver));
    }

    private static WorkflowHttpClient.Request request(URI uri) {
        return new WorkflowHttpClient.Request(uri.toString(), List.of(new WorkflowDraft.Header("Authorization", "Bearer secret-marker")));
    }

    private static URI named(URI uri) { return URI.create(uri.toString().replace("127.0.0.1", "fixture.invalid")); }

    @Test void connectsToExactlyTheCheckedDnsAnswerAndRetainsHost() throws Exception {
        var calls = new AtomicInteger();
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3), host -> {
            assertThat(host).isEqualTo("fixture.invalid");
            return new InetAddress[]{InetAddress.ofLiteral(calls.incrementAndGet() == 1 ? "127.0.0.1" : "169.254.1.1")};
        })) {
            server.respond("/feed", 200, "{\"ok\":true}");
            assertThat(client.fetch(request(named(server.url("/feed"))))).asString().isEqualTo("{\"ok\":true}");
            assertThat(calls).hasValue(1);
            assertThat(server.requests("/feed").getFirst().header("Host")).startsWith("fixture.invalid:");
        }
    }

    @Test void aCrossOriginRedirectDoesNotForwardAuthorization() throws Exception {
        try (var first = new FakeWorkflowServer(); var other = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            first.redirect("/feed", 302, other.url("/stolen").toString());
            var feedRequest = request(first.url("/feed"));
            assertThatThrownBy(() -> client.fetch(feedRequest))
                    .isInstanceOf(WorkflowException.class).hasMessageContaining("Fetch JSON").hasMessageNotContaining("secret-marker");
            assertThat(other.count("/stolen")).isZero();
        }
    }

    @Test void followsThreeSameOriginRedirectsWithConfiguredHeadersButNoCookies() throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            server.route("/a", e -> { e.getResponseHeaders().set("Set-Cookie", "secret=value"); e.getResponseHeaders().set("Location", "/b"); e.sendResponseHeaders(302, -1); });
            server.redirect("/b", 307, "/c");
            server.redirect("/c", 308, "/feed");
            server.respond("/feed", 200, "{}");
            assertThat(client.fetch(request(server.url("/a")))).asString().isEqualTo("{}");
            assertThat(server.requests("/feed").getFirst().header("Authorization")).isEqualTo("Bearer secret-marker");
            assertThat(server.requests("/feed").getFirst().header("Cookie")).isNull();
        }
    }

    @Test void rejectsFourthRedirect() throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            for (int i = 0; i < 4; i++) server.redirect("/" + i, 302, "/" + (i + 1));
            server.respond("/4", 200, "{}");
            var redirectChainRequest = request(server.url("/0"));
            assertThatThrownBy(() -> client.fetch(redirectChainRequest)).isInstanceOf(WorkflowException.class).hasMessageContaining("redirect");
            assertThat(server.count("/4")).isZero();
        }
    }

    @ParameterizedTest @ValueSource(strings = {"http://[broken", "file:///tmp/secret-marker", "http://secret-marker@localhost/a", "/a#secret-marker"})
    void rejectsMalformedOrUnsafeRedirects(String location) throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            server.redirect("/a", 302, location);
            var unsafeRedirectRequest = request(server.url("/a"));
            assertThatThrownBy(() -> client.fetch(unsafeRedirectRequest)).isInstanceOf(WorkflowException.class).hasMessageNotContaining("secret-marker");
        }
    }

    @ParameterizedTest @ValueSource(ints = {201, 204, 301, 400, 401, 403, 500})
    void rejectsNon200AndRecoversCapacity(int status) throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            server.respond("/bad", status, "secret-marker");
            server.respond("/ok", 200, "{}");
            var failingRequest = request(server.url("/bad"));
            for (int i = 0; i < 6; i++) {
                assertThatThrownBy(() -> client.fetch(failingRequest)).isInstanceOf(WorkflowException.class).hasMessageNotContaining("secret-marker").hasCause(null);
                assertThat(client.fetch(request(server.url("/ok")))).asString().isEqualTo("{}");
            }
        }
    }

    @Test void boundsBodyAtTwoMibAndRejectsCompression() throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            server.respond("/exact", 200, " ".repeat(2_097_152));
            server.respond("/big", 200, " ".repeat(2_097_153));
            server.route("/compressed", e -> { e.getResponseHeaders().set("Content-Encoding", "gzip"); e.sendResponseHeaders(200, 0); e.getResponseBody().write("secret-marker".getBytes()); });
            assertThat(client.fetch(request(server.url("/exact")))).hasSize(2_097_152);
            var oversizedRequest = request(server.url("/big"));
            assertThatThrownBy(() -> client.fetch(oversizedRequest)).isInstanceOf(WorkflowException.class).hasMessageContaining("large");
            var compressedRequest = request(server.url("/compressed"));
            assertThatThrownBy(() -> client.fetch(compressedRequest)).isInstanceOf(WorkflowException.class).hasMessageContaining("compression");
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void deadlineCoversBothHeadersAndBody(boolean afterHeaders) throws Exception {
        withEnoughTime(Duration.ofMillis(350), time -> {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try (var server = new FakeWorkflowServer(); var client = client(time)) {
                server.block("/slow", afterHeaders, entered, release);
                var slow = request(server.url("/slow"));
                var failure = catchThrowable(() -> client.fetch(slow));
                if (entered.getCount() > 0) return false;
                // The caller's own deadline, the worker's Apache response timeout, and the worker's check() all race to
                // end the call first, so any of their three messages proves the deadline won before the body was released.
                assertThat(failure).isInstanceOf(WorkflowException.class)
                        .satisfies(e -> assertThat(e.getMessage()).containsAnyOf("Fetch JSON: request timed out",
                                "Fetch JSON: request failed", "Fetch JSON: request cancelled or timed out"));
                return true;
            } finally { release.countDown(); }
        });
    }

    @Test void fourActiveRequestsRejectFifthAndRecoverAfterCompletion() throws Exception {
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(5)); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.block("/slow", true, entered, release);
            var futures = new ArrayList<java.util.concurrent.Future<byte[]>>();
            for (int i = 0; i < 4; i++) futures.add(callers.submit(() -> client.fetch(request(server.url("/slow")))));
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                var fifthRequest = request(server.url("/fifth"));
                assertThatThrownBy(() -> client.fetch(fifthRequest)).isInstanceOf(WorkflowException.class).hasMessageContaining("busy");
                assertThat(server.count("/fifth")).isZero();
            } finally { release.countDown(); }
            for (var future : futures) assertThat(future.get(3, TimeUnit.SECONDS)).asString().isEqualTo("{}");
            server.respond("/ok", 200, "{}");
            assertThat(client.fetch(request(server.url("/ok")))).asString().isEqualTo("{}");
        } finally { release.countDown(); }
    }

    @Test void callerInterruptionCancelsBodyAndPreservesInterruptFlag() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var interrupted = new AtomicBoolean();
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(5))) {
            server.block("/slow", true, entered, release);
            var caller = Thread.ofVirtual().start(() -> {
                failure.set(catchThrowable(() -> client.fetch(request(server.url("/slow")))));
                interrupted.set(Thread.currentThread().isInterrupted());
            });
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            caller.join(2000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(WorkflowException.class);
            assertThat(interrupted).isTrue();
        } finally { release.countDown(); }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void timedOutDnsWorkersRetainAllPermitsUntilTheyActuallyExit(boolean media) throws Exception {
        withEnoughTime(Duration.ofMillis(400), time -> {
            var entered = new CountDownLatch(4);
            var release = new CountDownLatch(1);
            var resolved = new CountDownLatch(4);
            try (var server = new FakeWorkflowServer(); var client = client(time, host -> {
                entered.countDown();
                boolean done = false;
                while (!done) {
                    try { release.await(); done = true; } catch (InterruptedException _) { /* simulate uncancellable DNS */ }
                }
                resolved.countDown();
                return new InetAddress[]{InetAddress.ofLiteral("127.0.0.1")};
            }); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
                var results = new ArrayList<java.util.concurrent.Future<Throwable>>();
                for (int i = 0; i < 4; i++) results.add(callers.submit(() -> catchThrowable(() -> {
                    if (media) client.checkMedia(named(server.url("/late")));
                    else client.fetch(request(named(server.url("/late"))));
                })));
                try {
                    for (var result : results) assertThat(result.get(8, TimeUnit.SECONDS)).isInstanceOf(WorkflowException.class);
                    if (entered.getCount() > 0) return false;
                    var mediaUrl = named(server.url("/media"));
                    assertThatThrownBy(() -> client.checkMedia(mediaUrl)).isInstanceOf(WorkflowException.class).hasMessageContaining("busy");
                    var fifthRequest = request(server.url("/fifth"));
                    assertThatThrownBy(() -> client.fetch(fifthRequest)).isInstanceOf(WorkflowException.class).hasMessageContaining("busy");
                } finally { release.countDown(); }
                assertThat(resolved.await(3, TimeUnit.SECONDS)).isTrue();
                server.respond("/ok", 200, "{}");
                awaitCapacity(client, server.url("/ok"));
                assertThat(server.count("/late")).isZero();
                return true;
            } finally { release.countDown(); }
        });
    }

    @Test void mediaValidationUsesBoundedDnsButMakesNoHttpRequest() throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            client.checkMedia(named(server.url("/media")));
            assertThat(server.count("/media")).isZero();
            var linkLocalMediaUrl = URI.create("http://169.254.1.1/media");
            assertThatThrownBy(() -> client.checkMedia(linkLocalMediaUrl)).isInstanceOf(WorkflowException.class).hasMessageContaining("Build media URL");
        }
    }

    @Test void rejectsUntrustedTlsEvenThroughInjectedDns() throws Exception {
        try (var server = FakeWorkflowServer.untrustedHttps(); var client = client(Duration.ofSeconds(3))) {
            server.respond("/feed", 200, "{}");
            var untrustedRequest = request(named(server.url("/feed")));
            assertThatThrownBy(() -> client.fetch(untrustedRequest)).isInstanceOf(WorkflowException.class).hasCause(null);
            assertThat(server.count("/feed")).isZero();
        }
    }


    @Test void revalidatesDnsAtEveryRedirectConnection() throws Exception {
        var calls = new AtomicInteger();
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3), host ->
                new InetAddress[]{InetAddress.ofLiteral(calls.incrementAndGet() == 1 ? "127.0.0.1" : "169.254.1.1")})) {
            server.redirect("/feed", 302, "/next");
            server.respond("/next", 200, "{}");
            var feedRequest = request(named(server.url("/feed")));
            assertThatThrownBy(() -> client.fetch(feedRequest)).isInstanceOf(WorkflowException.class);
            assertThat(server.count("/feed")).isOne();
            assertThat(server.count("/next")).isZero();
            assertThat(calls).hasValue(2);
        }
    }

    @Test void mixedDnsAnswersPreventAnyConnection() throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3), host ->
                new InetAddress[]{InetAddress.ofLiteral("127.0.0.1"), InetAddress.ofLiteral("169.254.1.1")})) {
            var feedRequest = request(named(server.url("/feed")));
            assertThatThrownBy(() -> client.fetch(feedRequest)).isInstanceOf(WorkflowException.class);
            assertThat(server.count("/feed")).isZero();
        }
    }

    @Test void rejectsLiteralLoopbackWithoutConsultingAnAllowedDnsAnswer() throws Exception {
        try (var server = new FakeWorkflowServer(); var client = new WorkflowHttpClient(
                new WorkflowProperties(true, false, Duration.ofSeconds(1), Duration.ofSeconds(2), 4, 2_097_152, 3),
                new OutboundAddressPolicy(false, host -> new InetAddress[]{InetAddress.ofLiteral("192.168.1.1")}))) {
            var feedRequest = request(server.url("/feed"));
            assertThatThrownBy(() -> client.fetch(feedRequest)).isInstanceOf(WorkflowException.class);
            assertThat(server.count("/feed")).isZero();
        }
    }

    @Test void rejectsChunkedOverflowWithoutWaitingForTheResponseToFinish() throws Exception {
        var release = new CountDownLatch(1);
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(4)); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.route("/large", e -> {
                e.sendResponseHeaders(200, 0);
                e.getResponseBody().write(new byte[2_097_153]);
                e.getResponseBody().flush();
                try { release.await(); } catch (InterruptedException _) { Thread.currentThread().interrupt(); }
            });
            var result = callers.submit(() -> catchThrowable(() -> client.fetch(request(server.url("/large")))));
            assertThat(result.get(2, TimeUnit.SECONDS)).isInstanceOf(WorkflowException.class).hasMessageContaining("large");
        } finally { release.countDown(); }
    }

    @ParameterizedTest @ValueSource(ints = {302, 403})
    void doesNotDrainBlockedRedirectOrErrorBodies(int status) throws Exception {
        var release = new CountDownLatch(1);
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(4)); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.route("/blocked", e -> {
                e.getResponseHeaders().set("Location", "/ok");
                e.sendResponseHeaders(status, 0);
                e.getResponseBody().write('x');
                e.getResponseBody().flush();
                try { release.await(); } catch (InterruptedException _) { Thread.currentThread().interrupt(); }
            });
            server.respond("/ok", 200, "{}");
            var result = callers.submit(() -> {
                var blockedRequest = request(server.url("/blocked"));
                if (status == 302) assertThat(client.fetch(blockedRequest)).asString().isEqualTo("{}");
                else assertThatThrownBy(() -> client.fetch(blockedRequest)).isInstanceOf(WorkflowException.class).hasMessageContaining("403");
            });
            result.get(2, TimeUnit.SECONDS);
        } finally { release.countDown(); }
    }

    @Test void totalDeadlineStopsAContinuouslyTricklingBody() throws Exception {
        withEnoughTime(Duration.ofMillis(500), time -> {
            var finished = new CountDownLatch(1);
            var chunks = new AtomicInteger();
            try (var server = new FakeWorkflowServer(); var client = client(time)) {
                server.route("/trickle", e -> {
                    e.sendResponseHeaders(200, 0);
                    try {
                        while (!Thread.currentThread().isInterrupted()) {
                            e.getResponseBody().write(' ');
                            e.getResponseBody().flush();
                            chunks.incrementAndGet();
                            // Timed pacing models a slow peer.
                            if (finished.await(30, TimeUnit.MILLISECONDS)) break;
                        }
                    } catch (InterruptedException _) { Thread.currentThread().interrupt(); }
                });
                var trickling = request(server.url("/trickle"));
                assertThat(catchThrowable(() -> client.fetch(trickling))).isInstanceOf(WorkflowException.class);
                return chunks.get() > 1;
            } finally { finished.countDown(); }
        });
    }

    @Test void closeCancelsActiveRequestsAndRejectsFurtherWork() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(10)); var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            server.block("/slow", true, entered, release);
            var result = callers.submit(() -> catchThrowable(() -> client.fetch(request(server.url("/slow")))));
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            client.close();
            assertThat(result.get(2, TimeUnit.SECONDS)).isInstanceOf(WorkflowException.class);
            var nextRequest = request(server.url("/next"));
            assertThatThrownBy(() -> client.fetch(nextRequest)).isInstanceOf(WorkflowException.class).hasMessageContaining("closed");
            var nextMediaUrl = server.url("/next");
            assertThatThrownBy(() -> client.checkMedia(nextMediaUrl)).isInstanceOf(WorkflowException.class).hasMessageContaining("closed");
            long deadline = in(Duration.ofSeconds(3));
            assertThatThrownBy(() -> client.fetch(nextRequest, Slots.PLAY, deadline)).isInstanceOf(WorkflowException.class).hasMessageContaining("closed");
        } finally { release.countDown(); }
    }

    @ParameterizedTest @ValueSource(strings = {"Host", "Cookie", "Connection", "Proxy-Authorization", "Accept-Encoding", "Content-Length", "Transfer-Encoding"})
    void neverSendsTransportOrCookieHeaderOverrides(String header) throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            var request = new WorkflowHttpClient.Request(server.url("/feed").toString(), List.of(new WorkflowDraft.Header(header, "secret-marker")));
            assertThatThrownBy(() -> client.fetch(request)).isInstanceOf(WorkflowException.class).hasMessageNotContaining("secret-marker");
            assertThat(server.count("/feed")).isZero();
        }
    }

    private static void awaitCapacity(WorkflowHttpClient client, URI uri) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (true) {
            try { assertThat(client.fetch(request(uri))).asString().isEqualTo("{}"); return; }
            catch (WorkflowException failure) {
                // On a slow machine the client's own short timeout can come before the answer.
                boolean mayPass = failure.getMessage().contains("busy") || failure.getMessage().contains("timed out");
                if (!mayPass || System.nanoTime() >= until) throw failure;
                Thread.yield();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///tmp/token", "ftp://host/a", "https://secret@host/a", "https://host/a#token", "//host/a", "http://host:0/a", "http://host:65536/a", "http://[fe80::1%25eth0]/"})
    void rejectsUnsafeUriSyntax(String url) {
        assertThatThrownBy(() -> WorkflowHttpClient.parse(url)).isInstanceOf(WorkflowException.class).hasMessageNotContaining("token");
    }

    @Test void aBlockedAddressSaysSo() throws Exception {
        try (var server = new FakeWorkflowServer(); var client = new WorkflowHttpClient(
                new WorkflowProperties(true, false, Duration.ofSeconds(1), Duration.ofSeconds(3), 4, 2_097_152, 3),
                new OutboundAddressPolicy(false, host -> new InetAddress[]{InetAddress.ofLiteral("127.0.0.1")}))) {
            server.respond("/data", 200, "{}");
            var data = request(named(server.url("/data")));

            assertThatThrownBy(() -> client.fetch(data)).isInstanceOf(WorkflowException.class)
                    .hasMessageContaining("address not allowed");
            assertThat(server.count("/data")).isZero();
        }
    }

    @Test void noFailureRevealsTheUrlOrAHeaderValue() throws Exception {
        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        var loopback = (OutboundAddressPolicy.Resolver) host -> new InetAddress[]{InetAddress.ofLiteral("127.0.0.1")};
        var properties = new WorkflowProperties(true, true, Duration.ofSeconds(1), Duration.ofMillis(600), 4, 1_024, 3);
        try (var server = new FakeWorkflowServer();
             var client = new WorkflowHttpClient(properties, new OutboundAddressPolicy(true, loopback));
             var refusing = new WorkflowHttpClient(properties, new OutboundAddressPolicy(false, loopback))) {
            server.respond("/secret-path/large", 200, "x".repeat(2_000));
            server.route("/secret-path/gzip", exchange -> {
                exchange.getResponseHeaders().set("Content-Encoding", "gzip");
                exchange.sendResponseHeaders(200, 1);
                try (exchange; var out = exchange.getResponseBody()) {
                    out.write('x');
                }
            });
            var never = new CountDownLatch(1);
            server.route("/secret-path/slow", exchange -> {
                exchange.sendResponseHeaders(200, 0);
                try (exchange; var out = exchange.getResponseBody()) {
                    for (int i = 0; i < 50 && !never.await(100, TimeUnit.MILLISECONDS); i++) {
                        out.write('x');
                        out.flush();
                    }
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                } catch (java.io.IOException _) {
                    // the client gave up
                }
            });
            String query = "?token=secret-token";
            for (Runnable call : new Runnable[] {
                    () -> client.fetch(request(URI.create(server.url("/secret-path/large") + query))),
                    () -> client.fetch(request(URI.create(server.url("/secret-path/gzip") + query))),
                    () -> client.fetch(request(URI.create(server.url("/secret-path/slow") + query))),
                    () -> client.fetch(request(URI.create("http://127.0.0.1:" + closedPort + "/secret-path" + query))),
                    () -> refusing.fetch(request(URI.create(server.url("/secret-path/large") + query)))}) {
                WorkflowException failure = catchThrowableOfType(WorkflowException.class, call::run);

                assertThat(failure).hasNoCause();
                assertThat(failure.getMessage()).doesNotContain("secret");
            }
        }
    }

    @Test void invalidRequestSettingsAndHeadersAreRefusedBeforeConnecting() throws Exception {
        try (var server = new FakeWorkflowServer(); var client = client(Duration.ofSeconds(3))) {
            String url = server.url("/feed").toString();
            List<WorkflowDraft.Header> seventeen = new ArrayList<>();
            for (int i = 0; i < 17; i++) seventeen.add(new WorkflowDraft.Header("X-H" + i, "v"));
            var badHeaders = new ArrayList<WorkflowDraft.Header>();
            badHeaders.add(null);

            assertThatThrownBy(() -> client.fetch(null)).hasMessage("Fetch JSON: invalid request settings");
            assertThatThrownBy(() -> client.fetch(new WorkflowHttpClient.Request(url, null)))
                    .hasMessage("Fetch JSON: invalid request settings");
            assertThatThrownBy(() -> client.fetch(new WorkflowHttpClient.Request(url, seventeen)))
                    .hasMessage("Fetch JSON: invalid request settings");
            for (var headers : List.of(badHeaders,
                    List.of(new WorkflowDraft.Header(null, "v")),
                    List.of(new WorkflowDraft.Header("Bad Header", "v")),
                    List.of(new WorkflowDraft.Header("X-Value", null)),
                    List.of(new WorkflowDraft.Header("X-Value", "a\u0000b")),
                    List.of(new WorkflowDraft.Header("X-Value", "a\rb")),
                    List.of(new WorkflowDraft.Header("Proxy-Anything", "v")))) {
                assertThatThrownBy(() -> client.fetch(new WorkflowHttpClient.Request(url, headers)))
                        .hasMessage("Fetch JSON: invalid request header");
            }
            assertThat(server.count("/feed")).isZero();
        }
    }

    @Test void aMissingMediaAddressIsAnInvalidUrlAndARequestPrintsNothing() {
        try (var client = client(Duration.ofSeconds(3))) {
            assertThatThrownBy(() -> client.checkMedia(null)).hasMessage("Build media URL: invalid HTTP URL");
        }
        assertThat(new WorkflowHttpClient.Request("https://api.example/feed?token=secret",
                List.of(new WorkflowDraft.Header("Authorization", "Bearer secret")))).hasToString("Request");
    }
}
