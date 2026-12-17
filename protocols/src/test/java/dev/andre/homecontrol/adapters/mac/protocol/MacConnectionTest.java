package dev.andre.homecontrol.adapters.mac.protocol;

import dev.andre.homecontrol.adapters.net.DeviceTimeoutException;
import dev.andre.homecontrol.adapters.net.FakeWebSocketServer;
import dev.andre.homecontrol.adapters.net.PinnedTls;
import dev.andre.homecontrol.testsupport.Fixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class MacConnectionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final Hello PAIRED = new Hello("0.42.0", List.of(Hello.FEATURE_CONTROL), "Living Room Mac",
            FakeMacServer.CLIENT_KEY);
    private static final Hello PAIRING = new Hello("0.42.0", List.of(Hello.FEATURE_CONTROL), "Living Room Mac", null);
    private static final MacState MINIMAL = new MacState(null, false, null);
    private static final MacState FULL = new MacState("youtube", true,
            new MacNowPlaying("Big Buck Bunny", "playing", 12.5, 596.0));

    private final List<MacState> states = new CopyOnWriteArrayList<>();
    private final List<String> closes = new CopyOnWriteArrayList<>();
    private final List<MacRequest> requests = new CopyOnWriteArrayList<>();
    private final List<MacQuickConnect> quickConnects = new CopyOnWriteArrayList<>();
    private final List<MacJellyfinClient> jellyfinClients = new CopyOnWriteArrayList<>();
    private final MacConnection.Listener listener = new MacConnection.Listener() {
        @Override
        public void onRequest(MacRequest request) {
            requests.add(request);
        }

        @Override
        public void onQuickConnect(MacQuickConnect request) {
            quickConnects.add(request);
        }

        @Override
        public void onJellyfinClient(MacJellyfinClient client) {
            jellyfinClients.add(client);
        }

        @Override
        public void onState(MacState state) {
            states.add(state);
        }

        @Override
        public void onClosed(String reason) {
            closes.add(reason);
        }
    };
    private final List<MacConnection> connections = new CopyOnWriteArrayList<>();
    private FakeMacServer mac;

    @BeforeEach
    void startMac() throws IOException {
        mac = new FakeMacServer();
    }

    @AfterEach
    void stopMac() {
        connections.forEach(MacConnection::close);
        mac.close();
    }

    private MacConnection open() throws IOException {
        return open(PinnedTls.pinnedClient(mac.fingerprint(), TIMEOUT), mac.port(), TIMEOUT);
    }

    private MacConnection open(HttpClient http, int port, Duration requestTimeout) throws IOException {
        MacConnection connection = MacConnection.open(http, "127.0.0.1",
                new MacOptions(port, TIMEOUT, requestTimeout), listener);
        connections.add(connection);
        return connection;
    }

    private static <T> CompletableFuture<T> inBackground(Callable<T> call) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            try {
                result.complete(call.call());
            } catch (Exception e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    private static String fixture(String name) throws IOException {
        return Fixtures.read("mac/v1/" + name);
    }

    @Test
    void theMacsRequestsReachTheListenerAndTheAnswersTheMac() throws Exception {
        MacConnection connection = open();
        connection.hello(PAIRED);
        mac.pushRaw(fixture("play.json"));
        mac.pushRaw(fixture("refresh.json"));
        await().atMost(Duration.ofSeconds(5)).until(() -> requests.size() == 2);
        assertThat(requests).containsExactly(
                new MacRequest.Play(4, "jellyfin", "a1b2c3d4e5f60718293a4b5c6d7e8f90", false),
                new MacRequest.Refresh(6, "jellyfin", "jellyfin.resume"));

        // Requests never stand in for an answer: a ping after them still gets its pong.
        connection.ping();
        connection.answer(MacAnswer.PlayResult.played(4, "jellyfin-session", "Jellyfin"));
        connection.feedRail(7, new MacFeedRail("youtube.new", "New on YouTube", "failed", "YouTube did not answer.",
                null, List.of()));
        assertThat(mac.nextFeedOrAnswer()).isEqualTo(MacMessages.JSON.readTree(fixture("play-result-ok.json")));
        assertThat(mac.nextFeedOrAnswer()).isEqualTo(MacMessages.JSON.readTree(fixture("feed-rail.json")));
    }

    @Test
    void theMacsJellyfinMessagesReachTheListenerAndNeverTheAnswerQueue() throws Exception {
        MacConnection connection = open();
        connection.hello(PAIRED);
        mac.pushState("jellyfin-quick-connect.json");
        mac.pushState("jellyfin-client.json");
        mac.pushState("pong.json");
        await().atMost(Duration.ofSeconds(5)).until(() -> !quickConnects.isEmpty() && !jellyfinClients.isEmpty());
        assertThat(quickConnects).containsExactly(new MacQuickConnect(3, "482913"));
        assertThat(jellyfinClients).containsExactly(new MacJellyfinClient("e1d2c3b4a5968778695a4b3c2d1e0f9a",
                "b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b"));

        // They never stand in for an answer: a ping after them still gets its pong.
        connection.ping();
        connection.quickConnectResult(MacQuickConnectResult.approved(3));
        connection.jellyfin("http://jf.local:8096", "4c2a9e1f7b3d4a6e8c0f2b4d6a8e0c2f",
                "b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b");
        assertThat(mac.nextFeedOrAnswer("jellyfinQuickConnectResult"))
                .isEqualTo(MacMessages.JSON.readTree(fixture("jellyfin-quick-connect-result-ok.json")));
        assertThat(mac.nextFeedOrAnswer("jellyfin"))
                .isEqualTo(MacMessages.JSON.readTree(fixture("jellyfin.json")));
    }

    @Test
    void aKnownKeyIsWelcomedAndTheFirstStateFollows() throws IOException {
        assertThat(open().hello(PAIRED))
                .isEqualTo(new Welcome(1, "0.1.0", FakeMacServer.NAME, FakeMacServer.FEATURES));

        await().untilAsserted(() -> assertThat(states).containsExactly(MINIMAL));
    }

    @Test
    void aForgottenKeyIsUnpaired() throws IOException {
        mac.forgetPairings();
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.hello(PAIRED))
                .isInstanceOfSatisfying(MacPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(MacPairingException.Reason.UNPAIRED));
        await().until(() -> closes.size() == 1);
    }

    @Test
    void pairingReturnsTheMacsKeyAndName() throws IOException {
        PinnedTls.CapturingClient capturing = PinnedTls.capturingClient(TIMEOUT);

        assertThat(open(capturing.httpClient(), mac.port(), TIMEOUT).pair(PAIRING, TIMEOUT))
                .isEqualTo(new Paired(FakeMacServer.CLIENT_KEY, FakeMacServer.NAME));
        assertThat(capturing.lastFingerprint()).contains(mac.fingerprint());
    }

    @Test
    void theNewKeyIsWelcomedWhileThePairingConnectionIsStillOpen() throws IOException {
        mac.forgetPairings();
        Paired paired = open().pair(PAIRING, TIMEOUT);

        Hello withTheNewKey = new Hello("0.42.0", List.of(Hello.FEATURE_CONTROL), "Living Room Mac",
                paired.clientKey());
        assertThat(open().hello(withTheNewKey).features()).isEqualTo(FakeMacServer.FEATURES);
        assertThat(mac.connections()).isEqualTo(2);
    }

    @Test
    void aDeclinedPromptIsDeclined() throws IOException {
        mac.setPrompt(FakeMacServer.Prompt.DECLINE);
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.pair(PAIRING, TIMEOUT))
                .isInstanceOfSatisfying(MacPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(MacPairingException.Reason.DECLINED));
    }

    @Test
    void anUnansweredPromptTimesOut() throws IOException {
        mac.setPrompt(FakeMacServer.Prompt.IGNORE);
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.pair(PAIRING, Duration.ofSeconds(1)))
                .isInstanceOfSatisfying(MacPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(MacPairingException.Reason.TIMED_OUT));
    }

    @Test
    void aPromptTheMacTimesOutIsTimedOut() throws IOException {
        mac.setPrompt(FakeMacServer.Prompt.TIME_OUT);
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.pair(PAIRING, TIMEOUT))
                .isInstanceOfSatisfying(MacPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(MacPairingException.Reason.TIMED_OUT));
    }

    @Test
    void aMacThatNeverShowsThePromptTimesOutAsAnUnansweredRequest() throws IOException {
        mac.ignoreHellos(true);
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.pair(PAIRING, TIMEOUT)).isInstanceOf(DeviceTimeoutException.class);
    }

    @Test
    void aWelcomeWithoutControlV1IsRefused() throws IOException {
        mac.welcomeWith("""
                {"type":"welcome","protocol":1,"mmc":{"version":"9","name":"M"},"features":[]}""");
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.hello(PAIRED)).isExactlyInstanceOf(MacProtocolException.class);
    }

    @Test
    void aSecondPairingWhileAPromptIsOpenIsBusy() throws IOException {
        mac.holdPromptOpen(true);
        MacConnection first = open();
        CompletableFuture<Paired> firstPairing = inBackground(() -> first.pair(PAIRING, Duration.ofSeconds(10)));
        await().until(() -> mac.hellos() == 1);
        MacConnection second = open();

        assertThatThrownBy(() -> second.pair(PAIRING, TIMEOUT))
                .isInstanceOfSatisfying(MacPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(MacPairingException.Reason.BUSY));

        mac.holdPromptOpen(false);
        assertThat(firstPairing).succeedsWithin(TIMEOUT)
                .isEqualTo(new Paired(FakeMacServer.CLIENT_KEY, FakeMacServer.NAME));
    }

    @Test
    void anotherIdentityIsACertificateChange() throws IOException {
        try (FakeMacServer other = new FakeMacServer("other.invalid")) {
            HttpClient pinnedToTheFirst = PinnedTls.pinnedClient(mac.fingerprint(), TIMEOUT);

            assertThatThrownBy(() -> open(pinnedToTheFirst, other.port(), TIMEOUT))
                    .isInstanceOfSatisfying(MacPairingException.class,
                            e -> assertThat(e.reason()).isEqualTo(MacPairingException.Reason.CERTIFICATE_CHANGED));
            assertThat(other.connections()).isZero();
        }
    }

    @Test
    void anUnreachableMacIsNoCertificateChange() throws IOException {
        HttpClient pinned = PinnedTls.pinnedClient(mac.fingerprint(), TIMEOUT);
        int nobody = FakeWebSocketServer.closedPort();

        assertThatThrownBy(() -> open(pinned, nobody, TIMEOUT))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(MacProtocolException.class);
    }

    @Test
    void keysAndLinksArriveAsSent() throws Exception {
        MacConnection connection = open();
        connection.hello(PAIRED);

        connection.key("DPAD_UP", "startLong");
        connection.openLink("https://www.youtube.com/watch?v=x&ApiKey=s");

        JsonNode key = mac.nextCommand();
        assertThat(key.path("type").asString()).isEqualTo("key");
        assertThat(key.path("key").asString()).isEqualTo("DPAD_UP");
        assertThat(key.path("press").asString()).isEqualTo("startLong");
        JsonNode link = mac.nextCommand();
        assertThat(link.path("type").asString()).isEqualTo("openLink");
        assertThat(link.path("uri").asString()).isEqualTo("https://www.youtube.com/watch?v=x&ApiKey=s");
    }

    @Test
    void aPingIsAnsweredAndASilentMacTimesOut() throws IOException {
        MacConnection connection = open();
        connection.hello(PAIRED);
        connection.ping();

        mac.ignorePings(true);
        mac.pushRaw("{\"type\":\"pong\",\"id\":999}");

        assertThatThrownBy(connection::ping).isInstanceOf(DeviceTimeoutException.class);
    }

    @Test
    void aSilentHelloTimesOut() throws IOException {
        mac.ignoreHellos(true);
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.hello(PAIRED)).isInstanceOf(DeviceTimeoutException.class);
    }

    @Test
    void statesArriveInOrderAndUnknownMessagesAreSkipped() throws IOException {
        MacConnection connection = open();
        connection.hello(PAIRED);
        await().until(() -> states.size() == 1);

        mac.pushState("state-full.json");
        mac.pushRaw(fixture("unknown-type.json"));
        mac.pushState("state-minimal.json");

        await().untilAsserted(() -> assertThat(states).containsExactly(MINIMAL, FULL, MINIMAL));
        connection.ping();
    }

    @Test
    void theMacDroppingTheConnectionIsReportedOnce() throws IOException {
        MacConnection connection = open();
        connection.hello(PAIRED);
        await().until(() -> states.size() == 1);

        mac.dropConnections();

        await().until(() -> closes.size() == 1);
        await().during(Duration.ofMillis(500)).atMost(TIMEOUT).until(() -> closes.size() == 1);
        assertThatThrownBy(() -> connection.openLink("https://x.invalid/?ApiKey=s3cret"))
                .isInstanceOf(IOException.class)
                .hasMessageStartingWith("The Mac closed the connection")
                .hasMessageNotContaining("s3cret");
    }

    @Test
    void closingFailsARequestThatIsWaitingAtOnce() throws IOException {
        mac.ignoreHellos(true);
        MacConnection connection = open(PinnedTls.pinnedClient(mac.fingerprint(), TIMEOUT), mac.port(),
                Duration.ofSeconds(30));
        CompletableFuture<Welcome> hello = inBackground(() -> connection.hello(PAIRED));
        await().until(() -> mac.hellos() == 1);

        connection.close();

        assertThat(hello).failsWithin(Duration.ofSeconds(1)).withThrowableThat()
                .havingCause()
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(DeviceTimeoutException.class)
                .withMessage("The connection to the Mac was closed");
        assertThat(closes).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"paired\",\"name\":\"Mac Media Center\"}",
            "{\"type\":\"paired\",\"clientKey\":\"\",\"name\":\"Mac Media Center\"}",
            "{\"type\":\"paired\",\"clientKey\":\"  \",\"name\":\"Mac Media Center\"}",
            "{\"type\":\"paired\",\"clientKey\":42,\"name\":\"Mac Media Center\"}"})
    void aPairedWithoutAClientKeyIsRefused(String paired) throws IOException {
        mac.pairWith(paired);
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.pair(PAIRING, TIMEOUT))
                .isExactlyInstanceOf(MacProtocolException.class)
                .hasMessage("The Mac sent no client key");
    }

    @Test
    void aRejectionWithoutAReasonCodeIsAProtocolError() throws IOException {
        mac.pairWith("{\"type\":\"rejected\",\"reason\":\"Something new\"}");
        MacConnection pairing = open();
        assertThatThrownBy(() -> pairing.pair(PAIRING, TIMEOUT))
                .isExactlyInstanceOf(MacProtocolException.class)
                .hasMessageContaining("Something new");

        mac.welcomeWith("{\"type\":\"rejected\"}");
        MacConnection control = open();
        assertThatThrownBy(() -> control.hello(PAIRED)).isExactlyInstanceOf(MacProtocolException.class);
    }

    /** A Mac with a Home Control already connected refuses the second: a protocol error, not an unpairing. */
    @Test
    void aSecondHomeControlIsRefusedAsInUse() throws IOException {
        mac.welcomeWith(fixture("rejected-in-use.json"));
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.hello(PAIRED))
                .isExactlyInstanceOf(MacProtocolException.class)
                .isNotInstanceOf(MacPairingException.class)
                .hasMessage("Another Home Control is connected to this Mac");
    }

    @Test
    void anAnswerOfTheWrongKindIsAProtocolError() throws IOException {
        mac.welcomeWith(fixture("pair-prompt.json"));
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.hello(PAIRED)).isExactlyInstanceOf(MacProtocolException.class);
    }

    /** A connection without a socket: the test plays the frames, and no thread races the request it starts. */
    private MacConnection unopened() {
        return new MacConnection(new MacOptions(0, TIMEOUT, TIMEOUT), listener);
    }

    private static String pong(long id) {
        return "{\"type\":\"pong\",\"id\":" + id + "}";
    }

    /** Both are queued before the request reads: the rejection comes first, and only then the close. */
    @Test
    void anAnswerReceivedBeforeTheCloseStillReachesTheRequest() throws IOException {
        MacConnection connection = unopened();
        connection.expecting = true;
        connection.received(fixture("rejected-in-use.json"));
        connection.closedByTheMac("bye");

        assertThat(connection.next(TIMEOUT, _ -> false))
                .isEqualTo(new MacInbound.Rejected("inUse", "Another Home Control is connected to this Mac"));
        assertThatThrownBy(() -> connection.next(TIMEOUT, _ -> false))
                .isInstanceOf(IOException.class)
                .hasMessage("The Mac closed the connection: bye");
        assertThat(closes).containsExactly("bye");
    }

    /** Only the first end is queued, so a request reads one; and every later send fails with its reason. */
    @Test
    void theConnectionEndsOnce() throws IOException {
        MacConnection connection = unopened();
        connection.closedByTheMac("bye");
        connection.close();

        assertThatThrownBy(() -> connection.next(TIMEOUT, _ -> false)).hasMessage("The Mac closed the connection: bye");
        assertThat(connection.next(Duration.ofMillis(50), _ -> false)).isNull();
        assertThatThrownBy(connection::ping).isInstanceOf(IOException.class)
                .hasMessage("The Mac closed the connection: bye");
    }

    /** An answer that arrives while no request waits is dropped, so a Mac cannot fill memory between pings. */
    @Test
    void anAnswerNoRequestWaitsForIsDropped() throws IOException {
        MacConnection connection = unopened();
        connection.received(pong(1));
        connection.received(fixture("rejected-in-use.json"));

        connection.expecting = true;
        assertThat(connection.next(Duration.ofMillis(50), _ -> false)).isNull();
    }

    /** While a request waits, the Mac can queue a few answers and no more; the end of the connection still fits. */
    @Test
    void aRequestKeepsAFewAnswersAndTheEnd() throws IOException {
        MacConnection connection = unopened();
        connection.expecting = true;
        for (long id = 1; id <= MacConnection.MAX_ANSWERS + 3; id++) {
            connection.received(pong(id));
        }
        connection.closedByTheMac("bye");

        for (long id = 1; id <= MacConnection.MAX_ANSWERS; id++) {
            assertThat(connection.next(TIMEOUT, _ -> false)).isEqualTo(new MacInbound.Pong(id));
        }
        assertThatThrownBy(() -> connection.next(TIMEOUT, _ -> false)).hasMessage("The Mac closed the connection: bye");
    }

    /** Over the network: pongs nobody asked for, however many, do not keep the next ping from its own. */
    @Test
    void pongsNobodyAskedForDoNotDisturbTheNextPing() throws IOException {
        MacConnection connection = open();
        connection.hello(PAIRED);
        await().until(() -> states.size() == 1);

        for (int i = 0; i < MacConnection.MAX_ANSWERS * 2; i++) {
            mac.pushRaw(pong(1000 + i));
        }
        mac.pushState("state-full.json");
        await().until(() -> states.size() == 2);

        connection.ping();
    }

    /** The Mac's own words reach logs and messages on one line, and cut short. */
    @Test
    void aRefusalIsOneLineAndShort() {
        assertThat(MacConnection.refusal(new MacInbound.Rejected("odd", "Line one\r\nERROR forged\u202Eline\u2028end\t")))
                .isEqualTo("Line one  ERROR forged line end");
        assertThat(MacConnection.refusal(new MacInbound.Rejected("odd\ncode", " \n ")))
                .isEqualTo("The Mac refused (odd code)");
        assertThat(MacConnection.refusal(new MacInbound.Rejected(null, null))).isEqualTo("The Mac refused without a reason");

        String cut = MacConnection.refusal(new MacInbound.Rejected("odd", "x".repeat(1000)));
        assertThat(cut).hasSize(MacConnection.MAX_REFUSAL_CHARS).endsWith("x…");
        // A cut never splits a character outside the Basic Multilingual Plane.
        String emoji = MacConnection.refusal(new MacInbound.Rejected("odd",
                "x".repeat(MacConnection.MAX_REFUSAL_CHARS - 2) + "\uD83D\uDE00".repeat(10)));
        assertThat(emoji).hasSize(MacConnection.MAX_REFUSAL_CHARS - 1).endsWith("x…");
    }

    @Test
    void helloNeedsAKeyAndPairingMustNotSendOne() throws IOException {
        MacConnection connection = open();

        assertThatThrownBy(() -> connection.hello(PAIRING)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> connection.pair(PAIRED, TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
        assertThat(mac.hellos()).isZero();
    }
}
