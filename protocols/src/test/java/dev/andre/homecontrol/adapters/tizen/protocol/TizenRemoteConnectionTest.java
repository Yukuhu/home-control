package dev.andre.homecontrol.adapters.tizen.protocol;

import dev.andre.homecontrol.adapters.net.InsecureTls;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class TizenRemoteConnectionTest {

    private final HttpClient http = InsecureTls.httpClient(Duration.ofSeconds(2));
    private final BlockingQueue<String> reasons = new LinkedBlockingQueue<>();
    private FakeTizenServer fake;
    private TizenRemoteConnection connection;

    @BeforeEach
    void setUp() throws IOException {
        fake = new FakeTizenServer();
    }

    @AfterEach
    void tearDown() {
        if (connection != null) {
            connection.close();
        }
        fake.close();
    }

    private TizenRemoteConnection open(String token) throws IOException {
        connection = TizenRemoteConnection.open(http, "127.0.0.1", fake.options(), TizenChannel.WSS, token, reasons::add);
        return connection;
    }

    @Test
    void aKnownTokenConnectsWithoutAPrompt() throws IOException {
        TizenRemoteConnection opened = open(FakeTizenServer.TOKEN);

        assertThat(opened.awaitAuthorization(Duration.ofSeconds(2))).isEqualTo(TizenRemoteConnection.Authorization.CONNECTED);
        assertThat(opened.token()).isEmpty();
        assertThat(fake.queries().getLast()).contains("name=SG9tZSBDb250cm9s&token=73184052");
    }

    @Test
    void anAllowedPromptHandsOutAToken() throws IOException {
        fake.setAuthorization(FakeTizenServer.Authorization.ALLOW);
        TizenRemoteConnection opened = open(null);

        assertThat(opened.awaitAuthorization(Duration.ofSeconds(2))).isEqualTo(TizenRemoteConnection.Authorization.CONNECTED);
        assertThat(opened.token()).contains(FakeTizenServer.TOKEN);
        assertThat(fake.queries().getLast()).doesNotContain("token=");
    }

    @Test
    void aSetWithoutTokensTakesTheChannelOnTheRestPortInClear() throws Exception {
        try (FakeTizenServer old = FakeTizenServer.withoutTokenSupport()) {
            connection = TizenRemoteConnection.open(http, "127.0.0.1", old.options(), TizenChannel.WS, null, reasons::add);

            assertThat(connection.awaitAuthorization(Duration.ofSeconds(2)))
                    .isEqualTo(TizenRemoteConnection.Authorization.CONNECTED);
            connection.key("KEY_HOME");
            assertThat(old.nextKey()).isEqualTo("KEY_HOME");
        }
    }

    @Test
    void aTokenThatCameInClearIsNotTaken() throws Exception {
        try (FakeTizenServer old = FakeTizenServer.withoutTokenSupport()) {
            old.setIssueTokens(true);
            connection = TizenRemoteConnection.open(http, "127.0.0.1", old.options(), TizenChannel.WS, null, reasons::add);

            assertThat(connection.awaitAuthorization(Duration.ofSeconds(2)))
                    .isEqualTo(TizenRemoteConnection.Authorization.CONNECTED);
            assertThat(connection.token()).isEmpty();
        }
    }

    @Test
    void aTokenIsNeverSentInClear() throws Exception {
        try (FakeTizenServer old = FakeTizenServer.withoutTokenSupport()) {
            TizenOptions options = old.options();

            assertThatThrownBy(() -> TizenRemoteConnection.open(http, "127.0.0.1", options, TizenChannel.WS,
                    FakeTizenServer.TOKEN, reasons::add)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(FakeTizenServer.TOKEN);
            assertThat(old.connections()).isZero();
        }
    }

    @Test
    void aSetThatAnswersNotOverTlsIsNotTriedInClear() throws Exception {
        try (FakeTizenServer old = FakeTizenServer.withoutTokenSupport()) {
            TizenOptions options = old.options();

            assertThatThrownBy(() -> TizenRemoteConnection.open(http, "127.0.0.1", options, TizenChannel.WSS, null,
                    reasons::add)).isInstanceOf(IOException.class).hasMessageContaining("wss://127.0.0.1");
            assertThat(old.connections()).isZero();
        }
    }

    @Test
    void aDeniedPromptIsUnauthorized() throws IOException {
        fake.setAuthorization(FakeTizenServer.Authorization.DENY);

        assertThat(open(null).awaitAuthorization(Duration.ofSeconds(2))).isEqualTo(TizenRemoteConnection.Authorization.UNAUTHORIZED);
    }

    @Test
    void anUnansweredPromptIsNoAnswer() throws IOException {
        fake.setAuthorization(FakeTizenServer.Authorization.IGNORE);

        assertThat(open(null).awaitAuthorization(Duration.ofSeconds(1))).isEqualTo(TizenRemoteConnection.Authorization.NO_ANSWER);
    }

    @Test
    void theTvHangingUpBeforeAnsweringFailsTheAuthorization() throws Exception {
        fake.setAuthorization(FakeTizenServer.Authorization.IGNORE);
        TizenRemoteConnection opened = open(null);

        fake.dropConnections();

        assertThatThrownBy(() -> opened.awaitAuthorization(Duration.ofSeconds(5)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("before answering");
    }

    @Test
    void aMessageThatIsNotJsonIsSkipped() throws Exception {
        fake.setAuthorization(FakeTizenServer.Authorization.IGNORE);
        TizenRemoteConnection opened = open(null);
        await().atMost(Duration.ofSeconds(5)).until(() -> !fake.queries().isEmpty());

        fake.sendRaw("garbage");
        fake.sendRaw("{\"event\":\"ms.channel.unauthorized\"}");

        assertThat(opened.awaitAuthorization(Duration.ofSeconds(5))).isEqualTo(TizenRemoteConnection.Authorization.UNAUTHORIZED);
    }

    @Test
    void sendsKeysAndLaunchesAndLearnsInstalledApps() throws Exception {
        TizenRemoteConnection opened = open(FakeTizenServer.TOKEN);
        opened.awaitAuthorization(Duration.ofSeconds(2));

        opened.key("KEY_HOME");
        assertThat(fake.nextKey()).isEqualTo("KEY_HOME");
        opened.launchApp(FakeTizenServer.NETFLIX, "DEEP_LINK");
        assertThat(fake.nextLaunch()).isEqualTo("3201907018807");
        opened.requestInstalledApps();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(opened.installedApps())
                .hasValueSatisfying(apps -> assertThat(apps).contains(new TizenApp("111299001912", "YouTube", 2))));
    }

    @Test
    void aTvThatIsThereAnswersAndOneThatFellSilentDoesNot() throws IOException {
        TizenRemoteConnection opened = open(FakeTizenServer.TOKEN);
        assertThat(opened.awaitAuthorization(Duration.ofSeconds(2))).isEqualTo(TizenRemoteConnection.Authorization.CONNECTED);

        assertThat(opened.answers(Duration.ofSeconds(2))).isTrue();
        assertThat(opened.installedApps()).isPresent();

        fake.fallSilent();
        assertThat(opened.answers(Duration.ofMillis(300))).isFalse();
        assertThat(reasons).isEmpty();
    }

    @Test
    void theTvClosingTheConnectionIsReportedOnce() throws Exception {
        open(FakeTizenServer.TOKEN).awaitAuthorization(Duration.ofSeconds(2));

        fake.dropConnections();

        assertThat(reasons.poll(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(reasons.poll(500, TimeUnit.MILLISECONDS)).isNull();
    }
}
