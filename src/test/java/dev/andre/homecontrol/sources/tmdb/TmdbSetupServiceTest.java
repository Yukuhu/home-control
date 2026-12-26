package dev.andre.homecontrol.sources.tmdb;

import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.security.Argon2PasswordHasher;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginRequiredException;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.security.PasswordRejectedException;
import dev.andre.homecontrol.security.RequestLoginContext;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretKeySource;
import dev.andre.homecontrol.storage.SecretStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class TmdbSetupServiceTest {

    static final String LOGIN_PASSWORD = "household pw 1";
    static final Instant NOW = Instant.parse("2026-09-16T10:00:00Z");

    @TempDir
    Path dir;

    SecretStore secretStore;
    LoginService loginService;
    JsonFileSourceSettings sources;
    TmdbClient client;
    TmdbSetupService setup;
    FakeTmdbServer fake;

    @BeforeEach
    void setUp() throws IOException {
        SecureRandom random = new SecureRandom();
        secretStore = new SecretStore(dir.resolve("secrets.json"),
                new SecretKeySource(null, dir.resolve("secret.key"), random), random);
        loginService = new LoginService(secretStore, new Argon2PasswordHasher(random), random);
        sources = new JsonFileSourceSettings(dir.resolve("sources.json"));
        fake = new FakeTmdbServer().withStandardResponses();
        TmdbProperties properties = new TmdbProperties(true, fake.apiBase(), null, Duration.ofSeconds(1),
                Duration.ofSeconds(2), 20, 40,
                Duration.ofHours(24), Duration.ofHours(24), null, true);
        client = new TmdbClient(properties);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        setup = new TmdbSetupService(client, sources, secretStore, loginService, clock);
    }

    @AfterEach
    void tearDown() {
        fake.close();
    }

    @Test
    void connectsWithABearerTokenAndSetsTheLoginPassword() {
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);

        TmdbSettings result = setup.connect(
                new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD), request);

        assertThat(result.credentialKind()).isEqualTo(TmdbCredential.Kind.BEARER);
        assertThat(result.connectedAt()).isEqualTo(NOW);
        assertThat(secretStore.secret(TmdbSettings.CREDENTIAL_SECRET)).contains(FakeTmdbServer.READ_TOKEN);
        assertThat(sources.get(TmdbSettings.SOURCE_ID, TmdbSettings.class, TmdbSettings::fromVersionOne))
                .contains(new TmdbSettings(TmdbCredential.Kind.BEARER, Instant.parse("2026-09-16T10:00:00Z")));
        assertThat(loginService.loginRequired()).isTrue();
        assertThat(fake.count("GET", "/3/authentication")).isEqualTo(1);
        assertThat(fake.last("GET", "/3/authentication").header("authorization"))
                .isEqualTo("Bearer " + FakeTmdbServer.READ_TOKEN);
    }

    @Test
    void connectsWithAnApiKey() {
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);

        TmdbSettings result = setup.connect(
                new TmdbSetupService.ConnectRequest(FakeTmdbServer.API_KEY, LOGIN_PASSWORD, LOGIN_PASSWORD), request);

        assertThat(result.credentialKind()).isEqualTo(TmdbCredential.Kind.API_KEY);
        assertThat(secretStore.secret(TmdbSettings.CREDENTIAL_SECRET)).contains(FakeTmdbServer.API_KEY);
    }

    @Test
    void aRejectedCredentialStoresNothing() {
        fake.respond("GET", "/3/authentication", 401, "authentication-invalid.json");
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);

        var rejectedToken = new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD);
        assertThatThrownBy(() -> setup.connect(rejectedToken, request))
                .isInstanceOf(TmdbException.class)
                .extracting(e -> ((TmdbException) e).kind())
                .isEqualTo(ContentSourceException.Kind.UNAUTHORIZED);

        assertThat(secretStore.hasSecrets()).isFalse();
        assertThat(setup.settings()).isEmpty();
        assertThat(loginService.loginRequired()).isFalse();
    }

    @Test
    void aMalformedCredentialIsInvalidInput() {
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);

        var malformedCredential = new TmdbSetupService.ConnectRequest("nope", LOGIN_PASSWORD, LOGIN_PASSWORD);
        assertThatThrownBy(() -> setup.connect(malformedCredential, request))
                .isInstanceOf(TmdbException.class)
                .hasMessage("Paste the API Read Access Token or the API key from your TMDB account settings")
                .extracting(e -> ((TmdbException) e).kind())
                .isEqualTo(ContentSourceException.Kind.INVALID_INPUT);

        assertThat(fake.requests()).isEmpty();
    }

    @Test
    void theFirstSecretNeedsAGoodPassword() {
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);

        var weakPassword = new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, "short", "short");
        assertThatThrownBy(() -> setup.connect(weakPassword, request))
                .isInstanceOf(PasswordRejectedException.class);

        assertThat(secretStore.hasSecrets()).isFalse();
        assertThat(fake.requests()).as("the password is checked before TMDB is asked").isEmpty();
    }

    @Test
    void laterConnectsNeedALoggedInBrowser() {
        setup.connect(new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD),
                new RequestLoginContext(new MockHttpServletRequest(), loginService));

        var reconnect = new TmdbSetupService.ConnectRequest(FakeTmdbServer.API_KEY, null, null);
        var anonymous = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        int asked = fake.requests().size();
        assertThatThrownBy(() -> setup.connect(reconnect, anonymous))
                .isInstanceOf(LoginRequiredException.class);
        assertThat(fake.requests()).as("the login is checked before TMDB is asked").hasSize(asked);
    }

    @Test
    void checkSaysWhatWorks() {
        setup.connect(new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD),
                new RequestLoginContext(new MockHttpServletRequest(), loginService));

        assertThat(setup.check()).isEqualTo("TMDB accepted the read access token");
    }

    @Test
    void checkFailsWhenNotConnected() {
        assertThatThrownBy(setup::check)
                .isInstanceOf(TmdbException.class)
                .hasMessage("TMDB is not connected")
                .extracting(e -> ((TmdbException) e).kind())
                .isEqualTo(ContentSourceException.Kind.INVALID_INPUT);
    }

    @Test
    void disconnectRemovesSecretAndSettings() {
        setup.connect(new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD),
                new RequestLoginContext(new MockHttpServletRequest(), loginService));

        assertThat(setup.disconnect()).isTrue();
        assertThat(setup.disconnect()).as("nothing is left to disconnect").isFalse();

        assertThat(setup.credential()).isEmpty();
        assertThat(setup.settings()).isEmpty();
        assertThat(loginService.loginRequired()).isTrue();
    }

    /** A double click, or two tabs: the security log gets a line for every one that ended a connection. */
    @Test
    void onlyOneOfTwoDisconnectsAtOnceEndedTheConnection() {
        setup.connect(new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD),
                new RequestLoginContext(new MockHttpServletRequest(), loginService));
        // The first to remove the credential waits here until the other has come as far.
        AtomicInteger underWay = new AtomicInteger();
        loginService.onChange(() -> {
            underWay.incrementAndGet();
            await().until(() -> underWay.get() == 2);
        });
        Executor ownThread = Thread::startVirtualThread;

        var first = CompletableFuture.supplyAsync(setup::disconnect, ownThread);
        var second = CompletableFuture.supplyAsync(setup::disconnect, ownThread);

        assertThat(List.of(first.join(), second.join())).containsExactlyInAnyOrder(true, false);
        assertThat(setup.settings()).isEmpty();
    }

    @Test
    void aConnectAndADisconnectAreToldOnceTheyCanBeSeenAndARejectedKeyIsNot() {
        LoginContext browser = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        List<Optional<TmdbCredential>> seen = new ArrayList<>();
        setup.onChanged(() -> seen.add(setup.credential()));

        setup.connect(new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD),
                browser);
        fake.respond("GET", "/3/authentication", 401, "authentication-invalid.json");
        var rejected = new TmdbSetupService.ConnectRequest(FakeTmdbServer.API_KEY, null, null);
        assertThatThrownBy(() -> setup.connect(rejected, browser)).isInstanceOf(TmdbException.class);
        setup.disconnect();

        assertThat(seen).containsExactly(Optional.of(TmdbCredential.parse(FakeTmdbServer.READ_TOKEN)), Optional.empty());
    }

    @Test
    void credentialNeedsBothSettingsAndSecret() {
        setup.connect(new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD),
                new RequestLoginContext(new MockHttpServletRequest(), loginService));

        loginService.removeSecrets(List.of(TmdbSettings.CREDENTIAL_SECRET));

        assertThat(setup.credential()).isEmpty();
    }

    @Test
    void aStoredCredentialThatNoLongerParsesIsNoCredentialAndARequestPrintsNoSecret() {
        setup.connect(new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD),
                new RequestLoginContext(new MockHttpServletRequest(), loginService));

        secretStore.putSecrets(Map.of(TmdbSettings.CREDENTIAL_SECRET, "not a credential"));

        assertThat(setup.credential()).isEmpty();
        assertThat(new TmdbSetupService.ConnectRequest(FakeTmdbServer.READ_TOKEN, LOGIN_PASSWORD, LOGIN_PASSWORD))
                .hasToString("ConnectRequest[redacted]");
    }
}
