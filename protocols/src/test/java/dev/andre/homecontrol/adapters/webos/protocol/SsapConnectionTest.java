package dev.andre.homecontrol.adapters.webos.protocol;

import dev.andre.homecontrol.adapters.net.DeviceText;
import dev.andre.homecontrol.adapters.net.DeviceTimeoutException;
import dev.andre.homecontrol.adapters.net.FakeWebSocketServer;
import dev.andre.homecontrol.adapters.net.InsecureTls;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SsapConnectionTest {

    private final HttpClient http = InsecureTls.httpClient(Duration.ofSeconds(2));
    private FakeSsapServer server;
    private SsapConnection connection;
    private final List<FakeWebSocketServer> scriptedTvs = new CopyOnWriteArrayList<>();

    static SsapOptions options(int port, int securePort) {
        return new SsapOptions(port, securePort, Duration.ofSeconds(2), Duration.ofSeconds(2));
    }

    @BeforeEach
    void startTv() throws IOException {
        server = new FakeSsapServer(false);
    }

    @AfterEach
    void stopTv() {
        if (connection != null) {
            connection.close();
        }
        server.close();
        scriptedTvs.forEach(FakeWebSocketServer::close);
    }

    private SsapConnection open() throws IOException {
        connection = SsapConnection.open(http, "127.0.0.1",
                options(server.port(), FakeWebSocketServer.closedPort()), reason -> { });
        return connection;
    }

    @Test
    void theRegisterMessageCarriesTheManifestAndOnlyAKnownKey() {
        JsonNode message = SsapMessages.JSON.readTree(SsapMessages.register(null));
        JsonNode payload = message.path("payload");

        assertThat(message.path("type").asString()).isEqualTo("register");
        assertThat(message.path("id").asString()).isEqualTo("register_0");
        assertThat(payload.path("pairingType").asString()).isEqualTo("PROMPT");
        assertThat(payload.path("forcePairing").asBoolean(true)).isFalse();
        assertThat(payload.has("client-key")).isFalse();
        assertThat(payload.path("manifest").path("manifestVersion").asInt()).isEqualTo(1);
        List<String> permissions = payload.path("manifest").path("permissions").valueStream()
                .map(JsonNode::asString).toList();
        assertThat(permissions).hasSize(37).contains("CONTROL_POWER", "READ_NETWORK_STATE");
        assertThat(SsapMessages.JSON.readTree(SsapMessages.register("k")).path("payload").path("client-key").asString())
                .isEqualTo("k");
    }

    @Test
    void aStoredKeyRegistersWithoutAPrompt() throws IOException {
        assertThat(open().register(FakeSsapServer.CLIENT_KEY,
                Duration.ofSeconds(1))).isEqualTo(FakeSsapServer.CLIENT_KEY);
    }

    @Test
    void pairingWaitsForTheUserToAccept() throws IOException {
        server.setPrompt(FakeSsapServer.Prompt.ACCEPT);

        assertThat(open().register(null, Duration.ofSeconds(2))).isEqualTo(FakeSsapServer.CLIENT_KEY);
    }

    @Test
    void aDeclinedPromptIsDeclined() throws IOException {
        server.setPrompt(FakeSsapServer.Prompt.DECLINE);
        SsapConnection opened = open();

        assertThatThrownBy(() -> opened.register(null, Duration.ofSeconds(2)))
                .isInstanceOfSatisfying(SsapPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(SsapPairingException.Reason.DECLINED))
                .hasMessageContaining("403");
    }

    @Test
    void anUnansweredPromptTimesOut() throws IOException {
        server.setPrompt(FakeSsapServer.Prompt.IGNORE);
        SsapConnection opened = open();

        assertThatThrownBy(() -> opened.register(null, Duration.ofSeconds(1)))
                .isInstanceOfSatisfying(SsapPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(SsapPairingException.Reason.TIMED_OUT));
    }

    /** The TV shows its prompt for a key it forgot too; the household's Allow there brings a new key. */
    @Test
    void aStoredKeyTheTvForgotWaitsForThePromptAndReturnsTheNewKey() throws Exception {
        server.setPrompt(FakeSsapServer.Prompt.IGNORE);
        server.forgetClients("a-new-key");
        SsapConnection opened = open();
        CountDownLatch asked = new CountDownLatch(1);
        CompletableFuture<String> key = CompletableFuture.supplyAsync(() -> {
            try {
                return opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(5), asked::countDown);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        assertThat(asked.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(key).isNotDone();
        server.answerPrompt(FakeSsapServer.Prompt.ACCEPT);

        assertThat(key.get(5, TimeUnit.SECONDS)).isEqualTo("a-new-key");
    }

    @Test
    void aStoredKeyTheTvForgotIsDeclinedWhenTheHouseholdSaysNo() throws IOException {
        server.setPrompt(FakeSsapServer.Prompt.DECLINE);
        SsapConnection opened = open();

        assertThatThrownBy(() -> opened.register("stale", Duration.ofSeconds(2)))
                .isInstanceOfSatisfying(SsapPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(SsapPairingException.Reason.DECLINED));
    }

    @Test
    void aStoredKeyTheTvForgotTimesOutWhenNobodyAnswersThePrompt() throws IOException {
        server.setPrompt(FakeSsapServer.Prompt.IGNORE);
        SsapConnection opened = open();

        assertThatThrownBy(() -> opened.register("stale", Duration.ofSeconds(1)))
                .isInstanceOfSatisfying(SsapPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(SsapPairingException.Reason.TIMED_OUT));
    }

    @Test
    void aStoredKeyTheTvKnowsAsksNobody() throws IOException {
        AtomicInteger prompts = new AtomicInteger();

        open().register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1), prompts::incrementAndGet);

        assertThat(prompts).hasValue(0);
    }

    @Test
    void concurrentRequestsGetTheirOwnAnswers() throws Exception {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));
        List<JsonNode> infos = new CopyOnWriteArrayList<>();
        List<JsonNode> volumes = new CopyOnWriteArrayList<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();

        Thread info = Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 20; i++) {
                try {
                    infos.add(opened.request(SsapUris.SYSTEM_INFO, SsapMessages.empty()));
                } catch (IOException e) {
                    failures.add(e);
                }
            }
        });
        Thread volume = Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 20; i++) {
                try {
                    volumes.add(opened.request(SsapUris.SET_VOLUME, SsapMessages.empty().put("volume", 20)));
                } catch (IOException e) {
                    failures.add(e);
                }
            }
        });
        info.join();
        volume.join();

        assertThat(failures).isEmpty();
        assertThat(infos).hasSize(20).allSatisfy(payload ->
                assertThat(payload.path("modelName").asString("")).isEqualTo("OLED55C9PLA"));
        assertThat(volumes).hasSize(20).allSatisfy(payload -> assertThat(payload.has("modelName")).isFalse());
    }

    @Test
    void garbageFromTheTvIsIgnored() throws IOException {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        server.sendRaw("not json");
        server.sendRaw("{\"type\":\"response\",\"id\":\"nobody\"}");

        assertThat(opened.request(SsapUris.SYSTEM_INFO, SsapMessages.empty()).path("modelName").asString(""))
                .isEqualTo("OLED55C9PLA");
    }

    @Test
    void anUnansweredRequestTimesOutAsSuch() throws IOException {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));
        server.ignoreRequests(SsapUris.SET_VOLUME);

        assertThatThrownBy(() -> opened.request(SsapUris.SET_VOLUME, SsapMessages.empty().put("volume", 5)))
                .isInstanceOf(DeviceTimeoutException.class)
                .hasMessageContaining("within 2 seconds");

        assertThat(opened.request(SsapUris.SYSTEM_INFO, SsapMessages.empty()).path("modelName").asString(""))
                .isEqualTo("OLED55C9PLA");
    }

    @Test
    void anErrorAnswerIsAnSsapException() throws IOException {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        assertThatThrownBy(() -> opened.request("ssap://nope/nothing", SsapMessages.empty()))
                .isInstanceOf(SsapException.class)
                .hasMessageContaining("404 no such service or method");
    }

    @Test
    void aRefusedLaunchCarriesTheTvsErrorText() throws IOException {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        assertThatThrownBy(() -> opened.request(SsapUris.LAUNCH, SsapMessages.empty().put("id", "com.example.missing")))
                .isInstanceOf(SsapException.class)
                .hasMessageContaining("500 Application error")
                .hasMessageContaining("was not found");
    }

    @Test
    void aSubscriptionDeliversTheFirstAnswerAndLaterPushes() throws Exception {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));
        BlockingQueue<String> apps = new LinkedBlockingQueue<>();

        opened.subscribe(SsapUris.FOREGROUND_APP, payload -> apps.add(payload.path("appId").asString("")));

        assertThat(apps.poll(5, TimeUnit.SECONDS)).isEqualTo("com.webos.app.home");
        server.changeForegroundApp("netflix");
        assertThat(apps.poll(5, TimeUnit.SECONDS)).isEqualTo("netflix");
    }

    @Test
    void buttonsUseOnePointerInputSocket() throws Exception {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        opened.button("UP");
        opened.button("DOWN");

        assertThat(server.nextButton()).isEqualTo("type:button\nname:UP\n\n");
        assertThat(server.nextButton()).isEqualTo("type:button\nname:DOWN\n\n");
        assertThat(server.connections()).isEqualTo(2);
    }

    @Test
    void thePointerSocketIsOpenedOnTheTvWhateverHostTheTvNames() throws Exception {
        // The TV's answer names the address; buttons still go to the TV and nowhere else.
        server.offerPointerSocket("ws://192.0.2.1:" + server.port() + FakeSsapServer.POINTER_PATH);
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        opened.button("UP");

        assertThat(server.nextButton()).isEqualTo("type:button\nname:UP\n\n");
    }

    @Test
    void aPointerSocketThatIsNoWebSocketIsRefusedWithAReason() throws IOException {
        server.offerPointerSocket("http://127.0.0.1:" + server.port() + FakeSsapServer.POINTER_PATH);
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        assertThatThrownBy(() -> opened.button("UP"))
                .isInstanceOf(SsapException.class)
                .hasMessage("The TV offered an unusable pointer input socket");
    }

    @Test
    void aMalformedPointerSocketIsRefusedWithAReason() throws IOException {
        server.offerPointerSocket("ws://127.0.0.1:" + server.port() + "/not a path");
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        assertThatThrownBy(() -> opened.button("UP"))
                .isInstanceOf(SsapException.class)
                .hasMessage("The TV offered an unusable pointer input socket");
    }

    @Test
    void connectsOverTlsWhenTheTvOffersBoth() throws IOException {
        try (FakeSsapServer tls = new FakeSsapServer(true)) {
            connection = SsapConnection.open(http, "127.0.0.1", options(server.port(), tls.port()), reason -> { });

            // The registration carries the client key: it crosses the LAN encrypted.
            connection.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));
            assertThat(tls.connections()).isEqualTo(1);
            assertThat(server.connections()).isZero();
        }
    }

    @Test
    void fallsBackToThePlainPortOnFirmwareWithoutTls() throws IOException {
        SsapConnection opened = open();

        assertThat(opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1)))
                .isEqualTo(FakeSsapServer.CLIENT_KEY);
        assertThat(server.connections()).isEqualTo(1);
    }

    @Test
    void connectsOverTlsWhenThePlainPortIsClosed() throws IOException {
        try (FakeSsapServer tls = new FakeSsapServer(true)) {
            connection = SsapConnection.open(http, "127.0.0.1",
                    options(FakeWebSocketServer.closedPort(), tls.port()), reason -> { });

            assertThat(connection.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1)))
                    .isEqualTo(FakeSsapServer.CLIENT_KEY);
        }
    }

    @Test
    void theTvDroppingTheConnectionIsReportedOnce() throws Exception {
        BlockingQueue<String> reasons = new LinkedBlockingQueue<>();
        connection = SsapConnection.open(http, "127.0.0.1",
                options(server.port(), FakeWebSocketServer.closedPort()), reasons::add);
        connection.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        // A reset, not a FIN: register() returns while the JDK WebSocket may still hand the registration to the
        // listener, and the JDK loses an end of stream that arrives then (see
        // WebOsSessionTest.startedWithLivenessCheck).
        server.resetConnections();

        assertThat(reasons.poll(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(reasons.poll(500, TimeUnit.MILLISECONDS)).isNull();
        // Refused because the connection is known to be closed, not after a request timeout.
        assertThatThrownBy(() -> connection.request(SsapUris.SYSTEM_INFO, SsapMessages.empty()))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(DeviceTimeoutException.class)
                .hasMessageStartingWith("The TV closed the connection:");
    }

    @Test
    void aTvThatNeverAnswersTheRegistrationTimesOut() throws IOException {
        SsapConnection opened = openScripted((tv, text) -> { });

        assertThatThrownBy(() -> opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1)))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(SsapException.class)
                .hasMessage("The TV did not answer the registration within 2 seconds");
    }

    @Test
    void aRegistrationWithoutAClientKeyIsRefused() throws IOException {
        SsapConnection opened = openScripted((tv, text) ->
                tv.send("{\"type\":\"registered\",\"id\":\"register_0\",\"payload\":{}}"));

        assertThatThrownBy(() -> opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1)))
                .isInstanceOf(SsapException.class)
                .hasMessage("The TV registered this client without a client key");
    }

    @Test
    void anErrorForAStoredKeyRejectsTheKey() throws IOException {
        SsapConnection opened = openScripted((tv, text) ->
                tv.send("{\"type\":\"error\",\"id\":\"register_0\",\"error\":\"401 insufficient permissions\"}"));

        assertThatThrownBy(() -> opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1)))
                .isInstanceOfSatisfying(SsapPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(SsapPairingException.Reason.KEY_REJECTED))
                .hasMessage("401 insufficient permissions");
    }

    /** The setup page shows the TV's answer to a registration: on one line, cut, and without a URL's query. */
    @Test
    void theTvsRegistrationErrorIsQuoted() throws IOException {
        SsapConnection echoing = openScripted((tv, text) -> tv.send("{\"type\":\"error\",\"id\":\"register_0\","
                + "\"error\":\"403 User denied\\nthe access to http://jf/Videos/1/stream?ApiKey=secret\"}"));

        assertThatThrownBy(() -> echoing.register(null, Duration.ofSeconds(1)))
                .isInstanceOfSatisfying(SsapPairingException.class,
                        e -> assertThat(e.reason()).isEqualTo(SsapPairingException.Reason.DECLINED))
                .hasMessage("403 User denied the access to http://jf/Videos/1/stream?…");
        echoing.close();

        SsapConnection chatty = openScripted((tv, text) -> tv.send("{\"type\":\"error\",\"id\":\"register_0\","
                + "\"error\":\"" + "x".repeat(1000) + "\"}"));

        assertThatThrownBy(() -> chatty.register(null, Duration.ofSeconds(1)))
                .isInstanceOf(SsapPairingException.class)
                .hasMessage("x".repeat(DeviceText.MAX_CHARS - 1) + "…");
    }

    @Test
    void anUnexpectedRegistrationAnswerIsRefused() throws IOException {
        SsapConnection opened = openScripted((tv, text) -> tv.send("{\"type\":\"hello\",\"id\":\"register_0\"}"));

        assertThatThrownBy(() -> opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1)))
                .isInstanceOf(SsapException.class)
                .hasMessage("Unexpected registration answer of type hello");
    }

    @Test
    void theTvHangingUpDuringRegistrationIsAnIOException() throws IOException {
        SsapConnection opened = openScripted((tv, text) -> tv.reset());

        assertThatThrownBy(() -> opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(5)))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(SsapException.class)
                .hasMessage("The TV closed the connection during registration");
    }

    @Test
    void closingFailsARequestStillWaitingAtOnce() throws Exception {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));
        server.ignoreRequests(SsapUris.SYSTEM_INFO);
        CompletableFuture<Throwable> waiting = CompletableFuture.supplyAsync(() -> {
            try {
                opened.request(SsapUris.SYSTEM_INFO, SsapMessages.empty());
                return null;
            } catch (IOException e) {
                return e;
            }
        });
        assertThat(server.nextRequest(SsapUris.SYSTEM_INFO)).isNotNull();

        opened.close();

        assertThat(waiting.get(1, TimeUnit.SECONDS))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(DeviceTimeoutException.class)
                .hasMessage("The connection to the TV was closed");
        assertThatThrownBy(() -> opened.request(SsapUris.SYSTEM_INFO, SsapMessages.empty()))
                .hasMessage("The connection to the TV was closed");
    }

    @Test
    void aRequestWaitingWhenTheTvHangsUpFailsAsClosed() throws Exception {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));
        server.ignoreRequests(SsapUris.SYSTEM_INFO);
        CompletableFuture<Throwable> waiting = CompletableFuture.supplyAsync(() -> {
            try {
                opened.request(SsapUris.SYSTEM_INFO, SsapMessages.empty());
                return null;
            } catch (IOException e) {
                return e;
            }
        });
        assertThat(server.nextRequest(SsapUris.SYSTEM_INFO)).isNotNull();

        server.resetConnections();

        assertThat(waiting.get(5, TimeUnit.SECONDS))
                .isInstanceOf(IOException.class)
                .isNotInstanceOf(DeviceTimeoutException.class)
                .hasMessageStartingWith("The TV closed the connection:");
    }

    @Test
    void aSubscriberThatFailsKeepsTheConnection() throws Exception {
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));
        BlockingQueue<String> apps = new LinkedBlockingQueue<>();

        opened.subscribe(SsapUris.FOREGROUND_APP, payload -> {
            apps.add(payload.path("appId").asString(""));
            throw new IllegalStateException("broken subscriber");
        });
        server.changeForegroundApp("netflix");

        assertThat(apps.poll(5, TimeUnit.SECONDS)).isEqualTo("com.webos.app.home");
        assertThat(apps.poll(5, TimeUnit.SECONDS)).isEqualTo("netflix");
        assertThat(opened.request(SsapUris.SYSTEM_INFO, SsapMessages.empty()).path("modelName").asString())
                .isEqualTo("OLED55C9PLA");
    }

    @Test
    void aTvThatOffersNoPointerSocketIsRefusedWithAReason() throws IOException {
        server.offerPointerSocket("");
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        assertThatThrownBy(() -> opened.button("UP"))
                .isInstanceOf(SsapException.class)
                .hasMessage("The TV did not offer a pointer input socket");
    }

    @Test
    void aPointerSocketWithoutAPortIsOpenedOnTheTvsPortWithItsQuery() throws Exception {
        server.offerPointerSocket("ws://tv.invalid" + FakeSsapServer.POINTER_PATH + "?session=1");
        SsapConnection opened = open();
        opened.register(FakeSsapServer.CLIENT_KEY, Duration.ofSeconds(1));

        opened.button("HOME");

        assertThat(server.nextButton()).isEqualTo("type:button\nname:HOME\n\n");
    }

    @Test
    void anAnswerWithAFalseReturnValueIsRefusedWithTheTvsText() {
        JsonNode refused = SsapMessages.JSON.readTree(
                "{\"type\":\"response\",\"payload\":{\"returnValue\":false,\"errorText\":\"busy\"}}");
        JsonNode silent = SsapMessages.JSON.readTree("{\"type\":\"response\",\"payload\":{\"returnValue\":false}}");

        assertThatThrownBy(() -> SsapConnection.payloadOf("ssap://audio/setVolume", refused))
                .isInstanceOf(SsapException.class)
                .hasMessage("ssap://audio/setVolume failed: busy");
        assertThatThrownBy(() -> SsapConnection.payloadOf("ssap://audio/setVolume", silent))
                .hasMessage("ssap://audio/setVolume failed: the TV refused");
    }

    @Test
    void theTvsErrorTextIsQuotedWithoutTheStreamUrlsQuery() {
        JsonNode error = SsapMessages.JSON.readTree("{\"type\":\"error\",\"error\":\"500 Application error\","
                + "\"payload\":{\"errorText\":\"Cannot open\\nhttp://jf/Videos/1/stream?ApiKey=secret\"}}");
        JsonNode refused = SsapMessages.JSON.readTree("{\"type\":\"response\",\"payload\":{\"returnValue\":false,"
                + "\"errorText\":\"http://user:pass@jf/Videos/1/stream?ApiKey=secret\"}}");
        JsonNode chatty = SsapMessages.JSON.readTree("{\"type\":\"error\",\"error\":\"" + "x".repeat(1000) + "\"}");

        assertThatThrownBy(() -> SsapConnection.payloadOf("ssap://system.launcher/open", error))
                .hasMessage("ssap://system.launcher/open failed: 500 Application error"
                        + " (Cannot open http://jf/Videos/1/stream?…)");
        assertThatThrownBy(() -> SsapConnection.payloadOf("ssap://system.launcher/open", refused))
                .hasMessage("ssap://system.launcher/open failed: http://…@jf/Videos/1/stream?…");
        assertThatThrownBy(() -> SsapConnection.payloadOf("ssap://system.launcher/open", chatty))
                .hasMessageEndingWith("…")
                .hasMessageNotContaining("x".repeat(DeviceText.MAX_CHARS));
    }

    @Test
    void aHostNoUrlCanCarryIsUnreachable() throws IOException {
        var options = options(server.port(), FakeWebSocketServer.closedPort());

        assertThatThrownBy(() -> SsapConnection.open(http, "lg_tv.fritz.box", options, reason -> { }))
                .isInstanceOf(IOException.class);
    }

    private SsapConnection openScripted(FakeWebSocketServer.Handler tv) throws IOException {
        FakeWebSocketServer scripted = FakeWebSocketServer.plain(tv);
        scriptedTvs.add(scripted);
        connection = SsapConnection.open(http, "127.0.0.1",
                options(scripted.port(), FakeWebSocketServer.closedPort()), reason -> { });
        return connection;
    }
}
