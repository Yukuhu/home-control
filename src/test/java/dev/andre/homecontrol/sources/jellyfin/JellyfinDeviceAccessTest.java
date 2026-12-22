package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.content.JellyfinAccess;
import dev.andre.homecontrol.core.content.JellyfinAccess.Approval;
import dev.andre.homecontrol.core.content.JellyfinAccess.Link;
import dev.andre.homecontrol.core.content.JellyfinAccess.Refusal;
import dev.andre.homecontrol.security.Argon2PasswordHasher;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.security.RequestLoginContext;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretKeySource;
import dev.andre.homecontrol.storage.SecretStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static dev.andre.homecontrol.sources.jellyfin.FakeJellyfinServer.SERVER_ID;
import static dev.andre.homecontrol.sources.jellyfin.FakeJellyfinServer.USER_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@ExtendWith(OutputCaptureExtension.class)
class JellyfinDeviceAccessTest {

    private static final String LOGIN_PASSWORD = "household pw 1";
    private static final Duration WITHIN = Duration.ofSeconds(2);
    private static final String AUTHORIZE = "/QuickConnect/Authorize";

    @TempDir
    Path dir;

    SecretStore secretStore;
    LoginService loginService;
    JellyfinClient client;
    JellyfinSetupService setup;
    FakeJellyfinServer fake;
    JellyfinDeviceAccess access;
    /** One request's login: the first connect sets the household password, later ones need it. */
    LoginContext context;

    @BeforeEach
    void setUp() throws IOException {
        SecureRandom random = new SecureRandom();
        secretStore = new SecretStore(dir.resolve("secrets.json"),
                new SecretKeySource(null, dir.resolve("secret.key"), random), random);
        loginService = new LoginService(secretStore, new Argon2PasswordHasher(random), random);
        client = new JellyfinClient(new JellyfinProperties(true, Duration.ofSeconds(2), Duration.ofSeconds(5), 20,
                Duration.ofSeconds(30)), "0.8.0");
        setup = new JellyfinSetupService(client, new JsonFileSourceSettings(dir.resolve("sources.json")), secretStore,
                loginService);
        fake = new FakeJellyfinServer().withConnectableServer().respond("GET", "/Users", 200, "users.json");
        access = new JellyfinDeviceAccess(setup, client);
        context = new RequestLoginContext(new MockHttpServletRequest(), loginService);
    }

    @AfterEach
    void tearDown() {
        try {
            client.close();
        } finally {
            fake.close();
        }
    }

    private void connect(String deviceServerUrl, JellyfinSettings.AuthMode mode) {
        boolean password = mode == JellyfinSettings.AuthMode.PASSWORD;
        setup.connect(new JellyfinSetupService.ConnectRequest(fake.url() + "/", deviceServerUrl, mode, "andre",
                password ? "user pw" : null, password ? null : "api-key-123", LOGIN_PASSWORD, LOGIN_PASSWORD),
                context);
    }

    private void connect() {
        connect("http://nas.lan:8096", JellyfinSettings.AuthMode.PASSWORD);
    }

    /** Settings as saved by Setup, but with a device address that Setup's own checks would not have let through. */
    private void saveWith(String serverId, String deviceServerUrl) {
        connect();
        JellyfinSettings s = setup.settings().orElseThrow();
        setup.save(new JellyfinSettings(s.serverUrl(), URI.create(deviceServerUrl), serverId, s.serverName(),
                s.serverVersion(), s.userId(), s.userName(), s.authMode(), s.deviceId(), s.castReceiverId(),
                s.sessionLinks()));
    }

    @Test
    void tellsDevicesTheAddressForDevicesAndWhoHomeControlIs() {
        connect("http://nas.lan:8096", JellyfinSettings.AuthMode.PASSWORD);

        assertThat(access.endpoint()).contains(
                new JellyfinAccess.Endpoint(URI.create("http://nas.lan:8096"), SERVER_ID, USER_ID));
    }

    @Test
    void aServerUnderAPathKeepsItsPath() {
        connect("http://nas.lan/jellyfin", JellyfinSettings.AuthMode.PASSWORD);

        assertThat(access.endpoint()).contains(
                new JellyfinAccess.Endpoint(URI.create("http://nas.lan/jellyfin"), SERVER_ID, USER_ID));
    }

    @Test
    void anIpv6AddressIsTold() {
        connect("http://[fd00::10]:8096", JellyfinSettings.AuthMode.PASSWORD);

        assertThat(access.endpoint()).map(JellyfinAccess.Endpoint::serverUrl)
                .contains(URI.create("http://[fd00::10]:8096"));
    }

    @Test
    void tellsNothingBeforeAnyConnect() {
        assertThat(access.endpoint()).isEmpty();
    }

    @Test
    void tellsNothingAfterADisconnect() {
        connect();
        setup.disconnect();

        assertThat(access.endpoint()).isEmpty();
    }

    @Test
    void tellsNothingWithoutAStoredToken() {
        connect();
        loginService.removeSecrets(List.of(JellyfinSettings.TOKEN_SECRET));

        assertThat(setup.settings()).isPresent();
        assertThat(access.endpoint()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"http://localhost:8096", "http://127.0.0.1:8096", "http://jellyfin:8096"})
    void tellsNothingForAnAddressADeviceCannotReach(String address) {
        connect(address, JellyfinSettings.AuthMode.PASSWORD);

        assertThat(access.endpoint()).isEmpty();
    }

    @Test
    void tellsNothingForABlankServerId() {
        saveWith("", "http://nas.lan:8096");

        assertThat(access.endpoint()).isEmpty();
    }

    @Test
    void tellsNothingForAnAddressTheProtocolDoesNotAllow() {
        saveWith(SERVER_ID, "http://user:pw@nas.lan:8096");
        assertThat(access.endpoint()).isEmpty();
        saveWith(SERVER_ID, "ftp://nas.lan:8096");
        assertThat(access.endpoint()).isEmpty();
        saveWith(SERVER_ID, "http://nas.lan:8096/jellyfin?x=1");
        assertThat(access.endpoint()).isEmpty();
        saveWith(SERVER_ID, "http://nas.lan:8096/" + "a".repeat(2048));
        assertThat(access.endpoint()).isEmpty();
        saveWith(SERVER_ID, "http://nas.lan:8096/caf%C3%A9");
        assertThat(access.endpoint()).isPresent();
        saveWith("not an id", "http://nas.lan:8096");
        assertThat(access.endpoint()).isEmpty();
    }

    /** The protocol allows a port of 1 to 65535 when one is given; Java's URI takes any five digits. */
    @ParameterizedTest
    @CsvSource({"http://nas.lan:0, false", "http://nas.lan:65536, false", "http://[fd00::10]:70000, false",
            "http://nas.lan:1, true", "http://nas.lan:65535, true", "http://nas.lan, true"})
    void aPortIsToldOnlyFromOneTo65535(String address, boolean told) {
        saveWith(SERVER_ID, address);

        assertThat(access.endpoint().isPresent()).isEqualTo(told);
    }

    @Test
    void aServerIsToldToDevicesExactlyWhenItHasAnEndpoint(CapturedOutput output) {
        connect();
        assertToldExactlyWithAnEndpoint(output);
        saveWith(SERVER_ID, "http://localhost:8096");
        assertToldExactlyWithAnEndpoint(output);
        saveWith(SERVER_ID, "http://jellyfin:8096");
        assertToldExactlyWithAnEndpoint(output);
        saveWith(SERVER_ID, "http://nas.lan:70000");
        assertToldExactlyWithAnEndpoint(output);
        saveWith("not hex", "http://nas.lan:8096");
        assertToldExactlyWithAnEndpoint(output);
    }

    /** The rule agrees with endpoint() (which may warn, once) and itself logs nothing, even for a fresh cause. */
    private void assertToldExactlyWithAnEndpoint(CapturedOutput output) {
        String before = output.getAll();
        boolean told = JellyfinDeviceAccess.tellsDevices(setup.settings().orElseThrow());
        assertThat(output.getAll()).isEqualTo(before);
        assertThat(told).isEqualTo(access.endpoint().isPresent());
    }

    @Test
    void aLocalLookingAddressIsWarnedAboutOncePerAddress(CapturedOutput output) {
        connect("http://localhost:8096", JellyfinSettings.AuthMode.PASSWORD);

        access.endpoint();
        access.endpoint();

        assertThat(output.getAll().lines().filter(line -> line.contains("WARN")
                && line.contains("http://localhost:8096"))).hasSize(1);
    }

    @Test
    void eachRuleBreakingAddressIsWarnedAboutOnceWithItsCause(CapturedOutput output) {
        saveWith(SERVER_ID, "ftp://nas.lan:8096/a?token=secret#frag");
        access.endpoint();
        access.endpoint();
        saveWith(SERVER_ID, "http://nas.lan:8096/" + "a".repeat(2100));
        access.endpoint();
        saveWith("not an id", "http://other.lan:8096");
        access.endpoint();

        List<String> warnings = output.getAll().lines().filter(line -> line.contains("WARN")).toList();
        assertThat(warnings).hasSize(3);
        assertThat(warnings.get(0)).contains("address").contains("ftp://nas.lan:8096/a")
                .doesNotContain("secret").doesNotContain("frag");
        assertThat(warnings.get(1)).contains("address").contains("http://nas.lan:8096/aaa")
                .doesNotContain("a".repeat(300));
        assertThat(warnings.get(0)).doesNotContain("Connect Jellyfin again");
        assertThat(warnings.get(2)).contains("server id").contains("http://other.lan:8096")
                .contains("Connect Jellyfin again in Setup.");
    }

    @ParameterizedTest
    @EnumSource(JellyfinSettings.AuthMode.class)
    void approvesACodeForHomeControlsUserWithItsToken(JellyfinSettings.AuthMode mode) {
        connect("http://nas.lan:8096", mode);
        fake.respondJson("POST", AUTHORIZE, 200, "true");

        Approval approval = access.approveQuickConnect("048291", WITHIN);

        assertThat(approval).isEqualTo(new Approval.Approved());
        FakeJellyfinServer.Recorded request = fake.last("POST", AUTHORIZE);
        assertThat(request.query()).isEqualTo(Map.of("code", "048291", "userId", USER_ID));
        String token = mode == JellyfinSettings.AuthMode.PASSWORD ? FakeJellyfinServer.ACCESS_TOKEN : "api-key-123";
        assertThat(request.header("authorization")).contains("Token=\"" + token + "\"");
    }

    @Test
    void aServerUnderAPathIsAskedUnderIt() {
        connect();
        JellyfinSettings s = setup.settings().orElseThrow();
        setup.save(new JellyfinSettings(URI.create(fake.url() + "/jellyfin"), s.deviceServerUrl(), s.serverId(),
                s.serverName(), s.serverVersion(), s.userId(), s.userName(), s.authMode(), s.deviceId(),
                s.castReceiverId(), s.sessionLinks()));
        fake.respondJson("POST", "/jellyfin" + AUTHORIZE, 200, "true");

        assertThat(access.approveQuickConnect("048291", WITHIN)).isEqualTo(new Approval.Approved());

        assertThat(fake.requests("POST", "/jellyfin" + AUTHORIZE)).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "404|{}|EXPIRED|Jellyfin no longer knows this code.",
            "401|{}|APPROVAL_UNSUPPORTED|Jellyfin refused Home Control's credential for approving codes.",
            "403|{}|APPROVAL_UNSUPPORTED|Jellyfin refused Home Control's credential for approving codes.",
            "400|{}|FAILED|Jellyfin could not approve the code.",
            "500|{}|FAILED|Jellyfin could not approve the code.",
            "200|false|FAILED|Jellyfin could not approve the code.",
            "200|\"nonsense|FAILED|Jellyfin could not approve the code."})
    void eachAnswerOfJellyfinHasItsReason(int status, String body, Refusal why, String reason) {
        connect();
        fake.respondJson("POST", AUTHORIZE, status, body);

        assertThat(access.approveQuickConnect("048291", WITHIN)).isEqualTo(new Approval.Refused(why, reason));
    }

    @Test
    void withoutASignInItSaysSo() {
        assertThat(access.approveQuickConnect("048291", WITHIN)).isEqualTo(new Approval.Refused(
                Refusal.NOT_SIGNED_IN, "Home Control is not signed in to Jellyfin."));
        assertThat(fake.requests()).isEmpty();
    }

    /** Settings without a stored token: Home Control has nothing to approve with, and asks Jellyfin nothing. */
    @Test
    void withoutAStoredTokenItSaysSoAndAsksNothing() {
        connect();
        loginService.removeSecrets(List.of(JellyfinSettings.TOKEN_SECRET));

        assertThat(setup.settings()).isPresent();
        assertThat(access.approveQuickConnect("048291", WITHIN)).isEqualTo(new Approval.Refused(
                Refusal.NOT_SIGNED_IN, "Home Control is not signed in to Jellyfin."));
        assertThat(fake.requests("POST", AUTHORIZE)).isEmpty();
    }

    @Test
    void aServerThatDoesNotAnswerInTimeIsUnreachable() {
        connect();
        var release = new CountDownLatch(1);
        fake.holdQuickConnect(release);
        // The client's own request timeout never comes, so only the time given can end the call.
        try (var patient = new JellyfinClient(new JellyfinProperties(true, Duration.ofSeconds(2), Duration.ofMinutes(5),
                20, Duration.ofSeconds(30)), "0.8.0")) {
            Approval approval = new JellyfinDeviceAccess(setup, patient)
                    .approveQuickConnect("482913", Duration.ofMillis(300));

            assertThat(approval).isEqualTo(new Approval.Refused(Refusal.UNREACHABLE, "Jellyfin did not answer."));
        } finally {
            release.countDown();
        }
    }

    @Test
    void aServerThatRefusesTheConnectionIsUnreachable() {
        connect();
        fake.close();

        assertThat(access.approveQuickConnect("482913", WITHIN)).isEqualTo(new Approval.Refused(
                Refusal.UNREACHABLE, "Jellyfin did not answer."));
    }

    @Test
    void theCodeIsInNoLogLineAndNoReason(CapturedOutput output) {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("dev.andre.homecontrol"))
                .setLevel(ch.qos.logback.classic.Level.DEBUG);
        try {
            connect();
            String code = "73190462";
            fake.respondJson("POST", AUTHORIZE, 200, "true");
            assertThat(access.approveQuickConnect(code, WITHIN)).isEqualTo(new Approval.Approved());
            var reasons = new java.util.ArrayList<String>();
            for (int status : new int[] {404, 401, 403, 400, 500}) {
                fake.respondJson("POST", AUTHORIZE, status, "{}");
                reasons.add(refusedReason(access.approveQuickConnect(code, WITHIN)));
            }
            fake.respondJson("POST", AUTHORIZE, 200, "false");
            reasons.add(refusedReason(access.approveQuickConnect(code, WITHIN)));
            fake.respondJson("POST", AUTHORIZE, 200, "\"nonsense");
            reasons.add(refusedReason(access.approveQuickConnect(code, WITHIN)));
            var release = new CountDownLatch(1);
            fake.holdQuickConnect(release);
            try {
                reasons.add(refusedReason(access.approveQuickConnect(code, Duration.ofMillis(200))));
            } finally {
                release.countDown();
            }

            assertThat(reasons).hasSize(8).allSatisfy(reason -> assertThat(reason).doesNotContain(code));
            assertThat(output.getAll()).doesNotContain(code);
        } finally {
            ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("dev.andre.homecontrol")).setLevel(null);
        }
    }

    private static String refusedReason(Approval approval) {
        assertThat(approval).isInstanceOf(Approval.Refused.class);
        return ((Approval.Refused) approval).reason();
    }

    @Test
    void linksTheAppOfHomeControlsUserAndNoOthers() {
        assertThat(access.linkClient("mac-a", "app-1", USER_ID)).isEqualTo(Link.NOT_SIGNED_IN);
        connect();

        assertThat(access.linkClient("mac-a", "app-1", USER_ID)).isEqualTo(Link.LINKED);
        assertThat(access.linkClient("mac-a", "app-1", USER_ID)).isEqualTo(Link.UNCHANGED);

        assertThat(access.linkClient("mac-a", "app-2", "00000000000000000000000000000000"))
                .isEqualTo(Link.ANOTHER_USER);
        assertThat(setup.settings().orElseThrow().sessionLinks()).isEqualTo(Map.of("mac-a", "app-1"));

        String dashed = USER_ID.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5").toUpperCase();
        assertThat(access.linkClient("mac-a", "app-1", dashed)).isEqualTo(Link.UNCHANGED);
    }

    /**
     * Setup signs in to Jellyfin as another user while a device's announcement waits for the settings' lock. The
     * announced user is judged by the settings its link would be written into, so the earlier user's app is not
     * linked into the new user's settings.
     */
    @Test
    void anAnnouncementIsJudgedByTheSettingsItsLinkWouldGoInto() throws InterruptedException {
        connect();
        JellyfinSettings before = setup.settings().orElseThrow();
        AtomicReference<Link> answer = new AtomicReference<>();
        Thread announcement;
        synchronized (setup) {
            announcement = Thread.ofPlatform().start(() -> answer.set(access.linkClient("mac-a", "app-1", USER_ID)));
            await().atMost(Duration.ofSeconds(5)).until(() -> announcement.getState() == Thread.State.BLOCKED);
            // What a connect as another user saves, under the lock it holds for that.
            setup.save(new JellyfinSettings(before.serverUrl(), before.deviceServerUrl(), before.serverId(),
                    before.serverName(), before.serverVersion(), "0f0e0d0c0b0a09080706050403020100", "guest",
                    before.authMode(), before.deviceId(), before.castReceiverId(), before.sessionLinks()));
        }
        announcement.join(Duration.ofSeconds(5));

        assertThat(answer.get()).isEqualTo(Link.ANOTHER_USER);
        assertThat(setup.settings().orElseThrow().sessionLinks()).isEmpty();
    }

    @Test
    void anAppMovesFromAnotherDeviceWithALogLineNamingBoth(CapturedOutput output) {
        connect();
        setup.link("app-1", "shield-1");

        assertThat(access.linkClient("mac-a", "app-1", USER_ID)).isEqualTo(Link.LINKED);

        assertThat(setup.settings().orElseThrow().sessionLinks()).isEqualTo(Map.of("mac-a", "app-1"));
        assertThat(output.getAll().lines().filter(line -> line.contains("INFO") && line.contains("shield-1")
                && line.contains("mac-a"))).hasSize(1);
    }

    @Test
    void aSubscriberHearsAConnectAndADisconnectUntilItCloses() {
        var heard = new AtomicInteger();
        JellyfinAccess.Subscription subscription = access.subscribe(heard::incrementAndGet);

        connect();
        setup.disconnect();
        assertThat(heard).hasValue(2);

        subscription.close();
        subscription.close();
        connect();
        assertThat(heard).hasValue(2);
    }
}
