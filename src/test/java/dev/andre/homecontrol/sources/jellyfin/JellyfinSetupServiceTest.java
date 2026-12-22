package dev.andre.homecontrol.sources.jellyfin;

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
import dev.andre.homecontrol.storage.StorageException;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.util.Map;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class JellyfinSetupServiceTest {

    static final String LOGIN_PASSWORD = "household pw 1";
    private static final Duration WAIT = Duration.ofSeconds(5);

    @TempDir
    Path dir;

    SecretStore secretStore;
    LoginService loginService;
    JsonFileSourceSettings sources;
    JellyfinClient client;
    JellyfinSetupService setup;
    FakeJellyfinServer fake;

    @BeforeEach
    void setUp() throws IOException {
        SecureRandom random = new SecureRandom();
        secretStore = new SecretStore(dir.resolve("secrets.json"),
                new SecretKeySource(null, dir.resolve("secret.key"), random), random);
        loginService = new LoginService(secretStore, new Argon2PasswordHasher(random), random);
        sources = new JsonFileSourceSettings(dir.resolve("sources.json"));
        client = new JellyfinClient(new JellyfinProperties(true, Duration.ofSeconds(2), Duration.ofSeconds(5), 20,
                Duration.ofSeconds(30)), "0.8.0");
        setup = new JellyfinSetupService(client, sources, secretStore, loginService);
        fake = new FakeJellyfinServer().withConnectableServer();
    }

    @AfterEach
    void tearDown() {
        try {
            if (client != null) client.close();
        } finally {
            if (fake != null) fake.close();
        }
    }

    private JellyfinSetupService.ConnectRequest passwordRequest(String loginPassword, String loginConfirmation) {
        return new JellyfinSetupService.ConnectRequest(fake.url() + "/", null, JellyfinSettings.AuthMode.PASSWORD,
                "andre", "user pw", null, loginPassword, loginConfirmation);
    }

    @Test
    void connectsWithAPasswordAndStoresOnlyTheToken() throws IOException {
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);

        JellyfinSettings result = setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), request);

        assertThat(result.serverId()).isEqualTo(FakeJellyfinServer.SERVER_ID);
        assertThat(result.serverName()).isEqualTo("nas");
        assertThat(result.serverVersion()).isEqualTo("10.11.2");
        assertThat(result.userId()).isEqualTo(FakeJellyfinServer.USER_ID);
        assertThat(result.userName()).isEqualTo("andre");
        assertThat(result.castReceiverId()).isEqualTo("F007D354");
        assertThat(result.deviceServerUrl()).isEqualTo(result.serverUrl());
        assertThat(result.deviceId()).matches("[0-9a-f]{32}");

        assertThat(secretStore.secret(JellyfinSettings.TOKEN_SECRET)).contains(FakeJellyfinServer.ACCESS_TOKEN);

        String raw = java.nio.file.Files.readString(dir.resolve("sources.json"));
        assertThat(raw).doesNotContain(FakeJellyfinServer.ACCESS_TOKEN).doesNotContain("user pw");

        assertThat(loginService.loginRequired()).isTrue();
        assertThat(request.loggedIn()).isTrue();
    }

    @Test
    void theLoginPasswordIsCheckedBeforeContactingJellyfin() {
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);

        var weakPassword = passwordRequest("short", "short");
        assertThatThrownBy(() -> setup.connect(weakPassword, request))
                .isInstanceOf(PasswordRejectedException.class);

        assertThat(fake.requests()).isEmpty();
        assertThat(setup.settings()).isEmpty();
        assertThat(secretStore.hasSecrets()).isFalse();
    }

    @Test
    void unauthenticatedRequestsAreRejectedBeforeTheServerUrlIsValidated() {
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), new RequestLoginContext(new MockHttpServletRequest(), loginService));

        LoginContext unauthenticated = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        JellyfinSetupService.ConnectRequest badUrl = new JellyfinSetupService.ConnectRequest(
                "not a url", null, JellyfinSettings.AuthMode.PASSWORD, "andre", "user pw", null, null, null);

        assertThatThrownBy(() -> setup.connect(badUrl, unauthenticated)).isInstanceOf(LoginRequiredException.class);
    }

    @Test
    void connectsWithAnApiKeyByUserName() {
        fake.respond("GET", "/Users", 200, "users.json");
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        JellyfinSetupService.ConnectRequest connectRequest = new JellyfinSetupService.ConnectRequest(
                fake.url() + "/", null, JellyfinSettings.AuthMode.API_KEY, "andre", null, "api-key-123",
                LOGIN_PASSWORD, LOGIN_PASSWORD);

        JellyfinSettings result = setup.connect(connectRequest, request);

        assertThat(result.userId()).isEqualTo(FakeJellyfinServer.USER_ID);
        assertThat(result.castReceiverId()).isEqualTo("6F511C87");
        FakeJellyfinServer.Recorded usersRequest = fake.last("GET", "/Users");
        assertThat(usersRequest.header("authorization")).contains("Token=\"api-key-123\"");
        assertThat(secretStore.secret(JellyfinSettings.TOKEN_SECRET)).contains("api-key-123");
    }

    @Test
    void aSecretPersistenceFailureRevokesTheNewPasswordToken() throws IOException {
        preventSecretPersistence();
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        var connectRequest = passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD);

        assertThatThrownBy(() -> setup.connect(connectRequest, request))
                .isInstanceOf(StorageException.class).hasMessageContaining("Could not write")
                .hasMessageNotContaining(FakeJellyfinServer.ACCESS_TOKEN).hasMessageNotContaining("user pw");

        assertThat(fake.requests("POST", "/Users/AuthenticateByName")).hasSize(1);
        assertThat(fake.requests("POST", "/Sessions/Logout")).hasSize(1);
        assertThat(fake.last("POST", "/Sessions/Logout").header("authorization"))
                .contains("Token=\"" + FakeJellyfinServer.ACCESS_TOKEN + "\"");
        assertNoConnectionWasPersisted();
    }

    @Test
    void aSecretPersistenceFailureDoesNotRevokeAnExternallyManagedApiKey() throws IOException {
        preventSecretPersistence();
        fake.respond("GET", "/Users", 200, "users.json");
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        JellyfinSetupService.ConnectRequest connectRequest = new JellyfinSetupService.ConnectRequest(
                fake.url() + "/", null, JellyfinSettings.AuthMode.API_KEY, "andre", null, "api-key-123",
                LOGIN_PASSWORD, LOGIN_PASSWORD);

        assertThatThrownBy(() -> setup.connect(connectRequest, request))
                .isInstanceOf(StorageException.class).hasMessageContaining("Could not write")
                .hasMessageNotContaining("api-key-123");

        assertThat(fake.requests("GET", "/Users")).hasSize(1);
        assertThat(fake.last("GET", "/Users").header("authorization")).contains("Token=\"api-key-123\"");
        assertThat(fake.requests("POST", "/Sessions/Logout")).isEmpty();
        assertNoConnectionWasPersisted();
    }

    @Test
    void aFailedTokenRevocationPreservesTheSecretPersistenceError() throws IOException {
        preventSecretPersistence();
        fake.respondJson("POST", "/Sessions/Logout", 500, "{}");
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        var connectRequest = passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD);

        assertThatThrownBy(() -> setup.connect(connectRequest, request))
                .isInstanceOf(StorageException.class).hasMessageContaining("Could not write");

        assertThat(fake.requests("POST", "/Sessions/Logout")).hasSize(1);
        assertNoConnectionWasPersisted();
    }

    private void preventSecretPersistence() throws IOException {
        // Atomic replacement cannot overwrite a nonempty directory, even when tests run as root.
        Path secretFile = Files.createDirectory(dir.resolve("secrets.json"));
        Files.writeString(secretFile.resolve("existing-entry"), "keep");
    }

    private void assertNoConnectionWasPersisted() {
        assertThat(setup.settings()).isEmpty();
        assertThat(setup.connection()).isEmpty();
        assertThat(secretStore.secret(JellyfinSettings.TOKEN_SECRET)).isEmpty();
        assertThat(loginService.loginRequired()).isFalse();
        assertThat(dir.resolve("sources.json")).doesNotExist();
    }

    @Test
    void anUnknownUserIsNamed() {
        fake.respond("GET", "/Users", 200, "users.json");
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        JellyfinSetupService.ConnectRequest connectRequest = new JellyfinSetupService.ConnectRequest(
                fake.url() + "/", null, JellyfinSettings.AuthMode.API_KEY, "nobody", null, "api-key-123",
                LOGIN_PASSWORD, LOGIN_PASSWORD);

        assertThatThrownBy(() -> setup.connect(connectRequest, request))
                .isInstanceOf(JellyfinException.class)
                .extracting(e -> ((JellyfinException) e).kind())
                .isEqualTo(ContentSourceException.Kind.UNAUTHORIZED);
        assertThatThrownBy(() -> setup.connect(connectRequest, request))
                .hasMessage("No Jellyfin user named 'nobody'");
        assertThat(setup.settings()).isEmpty();
    }

    @Test
    void reconnectingKeepsTheDeviceIdAndLinksAndNeedsTheLogin() {
        LoginContext first = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        JellyfinSettings connected = setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), first);
        setup.save(connected.withSessionLink("shield", "jf-dev").withPlayer("shield", JellyfinSettings.Player.VLC));

        LoginContext unauthenticated = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        var reconnect = passwordRequest(null, null);
        assertThatThrownBy(() -> setup.connect(reconnect, unauthenticated))
                .isInstanceOf(LoginRequiredException.class);

        JellyfinSettings again = setup.connect(passwordRequest(null, null), first);

        assertThat(again.deviceId()).isEqualTo(connected.deviceId());
        assertThat(again.sessionLinks()).containsEntry("shield", "jf-dev");
        assertThat(again.player("shield")).isEqualTo(JellyfinSettings.Player.VLC);
        assertThat(fake.requests("POST", "/Sessions/Logout")).isEmpty();
    }

    @Test
    void checkReportsServerVersionAndUser() {
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), new RequestLoginContext(new MockHttpServletRequest(), loginService));

        assertThat(setup.check()).isEqualTo("Connected to nas (Jellyfin 10.11.2) as Andre");
    }

    @Test
    void disconnectRevokesAPasswordTokenAndKeepsTheLogin() {
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), new RequestLoginContext(new MockHttpServletRequest(), loginService));

        assertThat(setup.disconnect()).isTrue();
        assertThat(setup.disconnect()).as("nothing is left to disconnect").isFalse();

        FakeJellyfinServer.Recorded logout = fake.last("POST", "/Sessions/Logout");
        assertThat(logout.header("authorization")).contains("Token=\"" + FakeJellyfinServer.ACCESS_TOKEN + "\"");
        assertThat(setup.settings()).isEmpty();
        assertThat(loginService.loginRequired()).isTrue();
    }

    /** Two tabs, or two people: the security log gets a line for every one that ended a connection. */
    @Test
    void onlyOneOfTwoDisconnectsAtOnceEndedTheConnection() {
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        CountDownLatch release = new CountDownLatch(1);
        fake.holdLogout(release);
        Executor ownThread = Thread::startVirtualThread;
        var first = CompletableFuture.supplyAsync(setup::disconnect, ownThread);
        var second = CompletableFuture.supplyAsync(setup::disconnect, ownThread);
        await().atMost(WAIT).until(() -> fake.requests("POST", "/Sessions/Logout").size() == 2);

        release.countDown();

        assertThat(List.of(first.join(), second.join())).containsExactlyInAnyOrder(true, false);
        assertThat(setup.settings()).isEmpty();
    }

    @Test
    void connectingAndDisconnectingTellTheListenersOnlyOnceTheyAreDone() {
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        java.util.List<Boolean> connectedWhenTold = new java.util.concurrent.CopyOnWriteArrayList<>();
        setup.onChanged(() -> connectedWhenTold.add(setup.settings().isPresent()));
        var weakPassword = passwordRequest("short", "short");

        assertThatThrownBy(() -> setup.connect(weakPassword, request)).isInstanceOf(RuntimeException.class);
        assertThat(connectedWhenTold).isEmpty();

        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), request);
        setup.disconnect();

        assertThat(connectedWhenTold).containsExactly(true, false);
    }

    @Test
    void disconnectStillWorksWhenJellyfinIsDown() {
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), new RequestLoginContext(new MockHttpServletRequest(), loginService));
        fake.close();

        setup.disconnect();

        assertThat(setup.settings()).isEmpty();
    }

    @Test
    void disconnectDoesNotRevokeAnExternallyManagedApiKey() {
        fake.respond("GET", "/Users", 200, "users.json");
        LoginContext request = new RequestLoginContext(new MockHttpServletRequest(), loginService);
        setup.connect(new JellyfinSetupService.ConnectRequest(fake.url() + "/", null,
                JellyfinSettings.AuthMode.API_KEY, "andre", null, "api-key-123", LOGIN_PASSWORD, LOGIN_PASSWORD), request);

        setup.disconnect();

        assertThat(fake.requests("POST", "/Sessions/Logout")).isEmpty();
        assertThat(setup.settings()).isEmpty();
        assertThat(setup.connection()).isEmpty();
        assertThat(secretStore.secret(JellyfinSettings.TOKEN_SECRET)).isEmpty();
        assertThat(loginService.loginRequired()).isTrue();
    }

    @Test
    void linkingASessionReplacesItsPreviousDeviceAndBlankUnlinks() {
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), new RequestLoginContext(new MockHttpServletRequest(), loginService));

        setup.link("jf-1", "shield");
        setup.link("jf-1", "bedroom");
        assertThat(setup.settings().orElseThrow().sessionLinks()).containsExactlyEntriesOf(Map.of("bedroom", "jf-1"));

        setup.link("jf-1", "");
        assertThat(setup.settings().orElseThrow().sessionLinks()).isEmpty();
    }

    private RequestLoginContext browser() {
        return new RequestLoginContext(new MockHttpServletRequest(), loginService);
    }

    @Test
    void aConnectRequestPrintsNoSecret() {
        var request = new JellyfinSetupService.ConnectRequest("http://nas:8096", null, JellyfinSettings.AuthMode.API_KEY,
                "andre", "user pw", "api-key-123", "household pw 1", "household pw 1");

        assertThat(request.toString()).contains("http://nas:8096", "API_KEY", "andre")
                .doesNotContain("user pw", "api-key-123", "household pw 1");
    }

    @Test
    void withoutAModeTheLoginIsAPasswordLoginAndADeviceAddressIsKeptApart() {
        var request = new JellyfinSetupService.ConnectRequest(fake.url() + "/", "http://jellyfin.lan:8096/", null,
                "andre", null, null, LOGIN_PASSWORD, LOGIN_PASSWORD);

        JellyfinSettings result = setup.connect(request, browser());

        assertThat(result.authMode()).isEqualTo(JellyfinSettings.AuthMode.PASSWORD);
        assertThat(result.deviceServerUrl()).isEqualTo(URI.create("http://jellyfin.lan:8096"));
        assertThat(result.serverUrl()).isNotEqualTo(result.deviceServerUrl());
        assertThat(fake.last("POST", "/Users/AuthenticateByName").body()).contains("\"Pw\":\"\"");
    }

    @Test
    void aBlankUserNameOrApiKeyIsRefusedBeforeJellyfinIsAsked() {
        var noUser = new JellyfinSetupService.ConnectRequest(fake.url() + "/", null, JellyfinSettings.AuthMode.PASSWORD,
                " ", "user pw", null, LOGIN_PASSWORD, LOGIN_PASSWORD);
        var browser = browser();
        assertThatThrownBy(() -> setup.connect(noUser, browser))
                .isInstanceOf(JellyfinException.class).hasMessage("Enter the Jellyfin user name");

        var noKey = new JellyfinSetupService.ConnectRequest(fake.url() + "/", null, JellyfinSettings.AuthMode.API_KEY,
                "andre", null, " ", LOGIN_PASSWORD, LOGIN_PASSWORD);
        assertThatThrownBy(() -> setup.connect(noKey, browser))
                .isInstanceOf(JellyfinException.class).hasMessage("Enter the Jellyfin API key")
                .extracting(e -> ((JellyfinException) e).kind()).isEqualTo(ContentSourceException.Kind.INVALID_INPUT);

        assertThat(fake.requests("GET", "/Users")).isEmpty();
        assertThat(setup.settings()).isEmpty();
    }

    @Test
    void aLoginWithoutATokenOrUserIsNotKept() {
        fake.respondJson("POST", "/Users/AuthenticateByName", 200, "{\"AccessToken\":\"\",\"User\":{\"Id\":\"u1\"}}");
        var request = passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD);
        var browser = browser();
        assertThatThrownBy(() -> setup.connect(request, browser))
                .isInstanceOf(JellyfinException.class).hasMessage("Jellyfin did not return a usable login")
                .extracting(e -> ((JellyfinException) e).kind()).isEqualTo(ContentSourceException.Kind.BAD_RESPONSE);

        fake.respondJson("POST", "/Users/AuthenticateByName", 200, "{\"AccessToken\":\"tok\",\"User\":{}}");
        assertThatThrownBy(() -> setup.connect(request, browser))
                .hasMessage("Jellyfin did not return a usable login");
        assertThat(setup.settings()).isEmpty();
        assertThat(secretStore.secret(JellyfinSettings.TOKEN_SECRET)).isEmpty();
    }

    @Test
    void aUserWithoutACastReceiverGetsTheDefaultOne() {
        fake.respondJson("POST", "/Users/AuthenticateByName", 200,
                "{\"AccessToken\":\"tok\",\"User\":{\"Id\":\"" + FakeJellyfinServer.USER_ID + "\"}}");

        JellyfinSettings result = setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());

        assertThat(result.castReceiverId()).isEqualTo(JellyfinSettings.DEFAULT_CAST_RECEIVER_ID);
        assertThat(result.userName()).as("the name the user typed").isEqualTo("andre");
    }

    @Test
    void reconnectingWithANewPasswordTokenRevokesTheOldOne() {
        LoginContext household = browser();
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), household);
        fake.respondJson("POST", "/Users/AuthenticateByName", 200,
                "{\"AccessToken\":\"new-token\",\"User\":{\"Id\":\"" + FakeJellyfinServer.USER_ID + "\",\"Name\":\"andre\"}}");

        setup.connect(passwordRequest(null, null), household);

        assertThat(fake.last("POST", "/Sessions/Logout").header("authorization"))
                .contains("Token=\"" + FakeJellyfinServer.ACCESS_TOKEN + "\"");
        assertThat(secretStore.secret(JellyfinSettings.TOKEN_SECRET)).contains("new-token");
    }

    @Test
    void linkingAndCheckingNeedAConnection() {
        assertThatThrownBy(() -> setup.link("jf-1", "shield"))
                .isInstanceOf(JellyfinException.class).hasMessage("Jellyfin is not connected");
        assertThatThrownBy(() -> setup.check())
                .isInstanceOf(JellyfinException.class).hasMessage("Jellyfin is not connected");

        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        loginService.removeSecrets(List.of(JellyfinSettings.TOKEN_SECRET));

        assertThatThrownBy(() -> setup.check())
                .isInstanceOf(JellyfinException.class)
                .hasMessage("The Jellyfin token is missing; reconnect Jellyfin")
                .extracting(e -> ((JellyfinException) e).kind()).isEqualTo(ContentSourceException.Kind.UNAUTHORIZED);
    }

    @Test
    void linkingToNoDeviceUnlinksTheApp() {
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        setup.link("jf-1", "shield");

        setup.link("jf-1", null);

        assertThat(setup.settings().orElseThrow().sessionLinks()).isEmpty();
    }

    @Test
    void aRemovedChangeListenerHearsNothing() {
        var heard = new java.util.concurrent.atomic.AtomicInteger();
        Runnable remove = setup.onChanged(heard::incrementAndGet);

        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), new RequestLoginContext(new MockHttpServletRequest(), loginService));
        assertThat(heard).hasValue(1);
        remove.run();
        setup.disconnect();

        assertThat(heard).hasValue(1);
    }

    @Test
    void anAppIsLinkedToOneDeviceAndSaysWhatMoved() throws IOException {
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), new RequestLoginContext(new MockHttpServletRequest(), loginService));
        Path file = dir.resolve("sources.json");

        assertThat(setup.linkOwn("app-1", "mac-a", FakeJellyfinServer.USER_ID))
                .contains(new JellyfinSetupService.LinkChange(true, null));
        Object written = fileKey(file);
        assertThat(written).isNotNull();

        assertThat(setup.linkOwn("app-1", "mac-a", FakeJellyfinServer.USER_ID))
                .contains(new JellyfinSetupService.LinkChange(false, null));
        assertThat(fileKey(file)).as("nothing was written").isEqualTo(written);

        assertThat(setup.linkOwn("app-1", "mac-b", FakeJellyfinServer.USER_ID))
                .contains(new JellyfinSetupService.LinkChange(true, "mac-a"));
        assertThat(fileKey(file)).as("a write replaces the file").isNotEqualTo(written);
        assertThat(setup.settings().orElseThrow().sessionLinks()).isEqualTo(Map.of("mac-b", "app-1"));

        assertThat(setup.linkOwn("app-2", "mac-b", FakeJellyfinServer.USER_ID))
                .contains(new JellyfinSetupService.LinkChange(true, null));
        assertThat(setup.settings().orElseThrow().sessionLinks()).isEqualTo(Map.of("mac-b", "app-2"));
    }

    /** A connect saves the links as they are when it saves, so a link made while it asked Jellyfin is kept. */
    @Test
    void aConnectKeepsALinkMadeWhileItAskedJellyfin() throws Exception {
        LoginContext household = browser();
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), household);
        CountDownLatch release = new CountDownLatch(1);
        fake.holdLogin(release);
        CompletableFuture<JellyfinSettings> reconnect = CompletableFuture.supplyAsync(
                () -> setup.connect(passwordRequest(null, null), household));
        await().atMost(WAIT).until(() -> fake.requests("POST", "/Users/AuthenticateByName").size() == 2);

        setup.linkOwn("app-1", "mac-a", FakeJellyfinServer.USER_ID);
        release.countDown();

        assertThat(reconnect.get(WAIT.toSeconds(), TimeUnit.SECONDS).sessionLinks()).containsEntry("mac-a", "app-1");
        assertThat(setup.settings().orElseThrow().sessionLinks()).containsEntry("mac-a", "app-1");
    }

    /** A disconnect waits for a link under way, so the settings never come back without their token. */
    @Test
    void aDisconnectWaitsForALinkUnderWay() throws Exception {
        HeldSettings held = withHeldSettings();
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        CountDownLatch release = held.holdNextWrite();
        Thread link = Thread.ofPlatform().start(() -> setup.linkOwn("app-1", "mac-a", FakeJellyfinServer.USER_ID));
        assertThat(held.holding.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        Thread disconnect = Thread.ofPlatform().start(setup::disconnect);
        waitUntilBlockedOrDone(disconnect);
        release.countDown();
        link.join(WAIT);
        disconnect.join(WAIT);

        assertThat(setup.settings()).isEmpty();
    }

    /** A player choice waits for a link under way, so neither is lost. */
    @Test
    void aPlayerChoiceWaitsForALinkUnderWay() throws Exception {
        HeldSettings held = withHeldSettings();
        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        CountDownLatch release = held.holdNextWrite();
        Thread link = Thread.ofPlatform().start(() -> setup.linkOwn("app-1", "mac-a", FakeJellyfinServer.USER_ID));
        assertThat(held.holding.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        Thread choice = Thread.ofPlatform().start(() -> setup.choosePlayer("shield", JellyfinSettings.Player.VLC));
        waitUntilBlockedOrDone(choice);
        release.countDown();
        link.join(WAIT);
        choice.join(WAIT);

        JellyfinSettings settings = setup.settings().orElseThrow();
        assertThat(settings.sessionLinks()).containsEntry("mac-a", "app-1");
        assertThat(settings.player("shield")).isEqualTo(JellyfinSettings.Player.VLC);
    }

    @Test
    void forgettingADeviceRemovesItsLinkAndPlayerAndKeepsTheOthersAndTheSignIn() {
        JellyfinSettings connected = setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        setup.save(connected.withSessionLink("mac-a", "app-1").withSessionLink("shield", "jf-dev")
                .withPlayer("mac-a", JellyfinSettings.Player.VLC).withPlayer("shield", JellyfinSettings.Player.VLC)
                .withPlayer("bedroom", JellyfinSettings.Player.VLC));

        setup.forgetDevice("mac-a");
        setup.forgetDevice("bedroom");

        JellyfinSettings after = setup.settings().orElseThrow();
        assertThat(after.sessionLinks()).isEqualTo(Map.of("shield", "jf-dev"));
        assertThat(after.players()).isEqualTo(Map.of("shield", JellyfinSettings.Player.VLC));
        assertThat(setup.connection()).isPresent();
        assertThat(fake.requests("POST", "/Sessions/Logout")).isEmpty();
    }

    @Test
    void forgettingADeviceThatHasNoLinkOrPlayerWritesNothing() throws IOException {
        Path file = dir.resolve("sources.json");
        setup.forgetDevice("mac-a");
        assertThat(file).as("not connected").doesNotExist();

        JellyfinSettings connected = setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        setup.save(connected.withSessionLink("shield", "jf-dev"));
        Object written = fileKey(file);

        setup.forgetDevice("mac-a");

        assertThat(fileKey(file)).as("nothing was written").isEqualTo(written);
        assertThat(setup.settings().orElseThrow().sessionLinks()).isEqualTo(Map.of("shield", "jf-dev"));
    }

    /**
     * A disconnect removes every link and player choice, so a device forgotten while Jellyfin is disconnected leaves
     * nothing behind for the next connect to bring back.
     */
    @Test
    void aDeviceForgottenWhileJellyfinIsDisconnectedGetsNothingBackOnTheNextConnect() {
        RequestLoginContext browser = browser();
        JellyfinSettings connected = setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser);
        setup.save(connected.withSessionLink("mac-a", "app-1").withPlayer("mac-a", JellyfinSettings.Player.VLC));
        setup.disconnect();

        setup.forgetDevice("mac-a");
        JellyfinSettings reconnected = setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser);

        assertThat(reconnected.sessionLinks()).isEmpty();
        assertThat(reconnected.players()).isEmpty();
    }

    /** A forget waits for a link under way, so the other device's new link is kept. */
    @Test
    void aForgetWaitsForALinkUnderWay() throws Exception {
        HeldSettings held = withHeldSettings();
        JellyfinSettings connected = setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        setup.save(connected.withSessionLink("mac-a", "app-1"));
        CountDownLatch release = held.holdNextWrite();
        Thread link = Thread.ofPlatform().start(() -> setup.linkOwn("app-2", "mac-b", FakeJellyfinServer.USER_ID));
        assertThat(held.holding.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();

        Thread forget = Thread.ofPlatform().start(() -> setup.forgetDevice("mac-a"));
        waitUntilBlockedOrDone(forget);
        release.countDown();
        link.join(WAIT);
        forget.join(WAIT);

        assertThat(setup.settings().orElseThrow().sessionLinks()).isEqualTo(Map.of("mac-b", "app-2"));
    }

    @Test
    void aPlayerIsChosenOnlyOnceJellyfinIsConnected() {
        assertThatThrownBy(() -> setup.choosePlayer("shield", JellyfinSettings.Player.VLC))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Connect Jellyfin before choosing a player");

        setup.connect(passwordRequest(LOGIN_PASSWORD, LOGIN_PASSWORD), browser());
        setup.choosePlayer("shield", JellyfinSettings.Player.VLC);

        assertThat(setup.settings().orElseThrow().player("shield")).isEqualTo(JellyfinSettings.Player.VLC);
    }

    /**
     * A writer that shares the link's lock waits for it, blocked on the lock; one that does not has written and
     * finished by now. Either way it is time to let the link write.
     */
    private static void waitUntilBlockedOrDone(Thread writer) {
        await().atMost(WAIT).until(() -> writer.getState() == Thread.State.BLOCKED || !writer.isAlive());
    }

    /** Setup on settings whose next write can be held, so another writer can try its turn meanwhile. */
    private HeldSettings withHeldSettings() {
        HeldSettings held = new HeldSettings(dir.resolve("held-sources.json"));
        setup = new JellyfinSetupService(client, held, secretStore, loginService);
        return held;
    }

    /** Settings whose next write waits until released, before it takes the file's own lock. */
    private static final class HeldSettings extends JsonFileSourceSettings {

        /** Opens once a held write waits. */
        final CountDownLatch holding = new CountDownLatch(1);
        private final AtomicReference<CountDownLatch> next = new AtomicReference<>();

        HeldSettings(Path path) {
            super(path);
        }

        CountDownLatch holdNextWrite() {
            CountDownLatch release = new CountDownLatch(1);
            next.set(release);
            return release;
        }

        @Override
        public void put(String sourceId, Object settings) {
            CountDownLatch release = next.getAndSet(null);
            if (release != null) {
                holding.countDown();
                try {
                    release.await(WAIT.toSeconds(), TimeUnit.SECONDS);
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
            }
            super.put(sourceId, settings);
        }
    }

    /** Every write is an atomic rename, so a file that was written again is another file, even with the same bytes. */
    private static Object fileKey(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }
}
