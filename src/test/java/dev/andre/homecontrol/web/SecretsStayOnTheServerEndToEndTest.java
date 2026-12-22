package dev.andre.homecontrol.web;

import dev.andre.homecontrol.adapters.androidtv.AndroidTvSettings;
import dev.andre.homecontrol.adapters.androidtv.CertificateStore;
import dev.andre.homecontrol.adapters.androidtv.protocol.FakeRemoteServer;
import dev.andre.homecontrol.adapters.bluetooth.BluetoothSettings;
import dev.andre.homecontrol.adapters.bluetooth.bluez.BluetoothDeviceInfo;
import dev.andre.homecontrol.adapters.bluetooth.bluez.BluezClient;
import dev.andre.homecontrol.adapters.bluetooth.bluez.BluezFailure;
import dev.andre.homecontrol.adapters.bluetooth.bluez.FakeBluezClient;
import dev.andre.homecontrol.adapters.bluetooth.player.FakeMpvScript;
import dev.andre.homecontrol.adapters.cast.protocol.CastNamespaces;
import dev.andre.homecontrol.adapters.cast.protocol.FakeCastReceiver;
import dev.andre.homecontrol.adapters.mac.protocol.FakeMacServer;
import dev.andre.homecontrol.adapters.net.FakeWebSocketServer;
import dev.andre.homecontrol.adapters.sonos.FakeSonosHousehold;
import dev.andre.homecontrol.adapters.sonos.FakeSonosPlayer;
import dev.andre.homecontrol.adapters.tizen.protocol.FakeTizenServer;
import dev.andre.homecontrol.adapters.upnp.protocol.FakeUpnpRenderer;
import dev.andre.homecontrol.adapters.webos.protocol.FakeSsapServer;
import dev.andre.homecontrol.adapters.webos.protocol.SsapUris;
import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.content.RailSnapshot;
import dev.andre.homecontrol.content.RailStatus;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.sources.jellyfin.FakeJellyfinServer;
import dev.andre.homecontrol.sources.jellyfin.JellyfinCastMessages;
import dev.andre.homecontrol.sources.sports.calendar.FakeCalendarServer;
import dev.andre.homecontrol.sources.sports.thesportsdb.FakeTheSportsDbServer;
import dev.andre.homecontrol.sources.tmdb.FakeTmdbServer;
import dev.andre.homecontrol.sources.workflows.FakeWorkflowServer;
import dev.andre.homecontrol.sources.youtube.FakeGoogleServer;
import dev.andre.homecontrol.sources.youtube.YouTubeLoungeRouteExecutor;
import dev.andre.homecontrol.storage.SecretStore;
import dev.andre.homecontrol.testsupport.EventStreamReader;
import dev.andre.homecontrol.testsupport.TestCredentials;
import dev.andre.homecontrol.themes.ThemeCatalog;
import dev.andre.homecontrol.themes.ThemeDescriptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * No secret Home Control holds reaches a browser or the log. Every secret is stored through the forms and pairings a
 * household uses, each with a value found nowhere else; the fakes repeat what they are sent wherever real devices and
 * services do. The test then opens every page and plays on every kind of device while all of them answer, while the
 * devices refuse, while the services refuse and once the devices are gone. It looks for the values in all a browser
 * received: bodies, headers, flash attributes and the event stream.
 *
 * <p>A new GET mapping is opened by {@link #pages} or excused, with the reason, in {@link #EXCUSED}. A new kind of
 * secret is stored in {@link #storeEverySecret} and named in {@link #STORED}; one that devices get is played by
 * {@link #secretsTakeTheirRoutes} and looked for in {@link #devicesGotTheSecrets}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(SecretsStayOnTheServerEndToEndTest.FakeBluez.class)
@ExtendWith(OutputCaptureExtension.class)
class SecretsStayOnTheServerEndToEndTest {

    /** GET mappings {@link #pages} does not open, named as {@link #mapping} does. */
    private static final Map<String, String> EXCUSED = Map.of(
            "/events EventStreamController.events(LoginContext)",
            "a stream without an end: followed over HTTP for the whole test",
            "/error BasicErrorController.errorHtml(HttpServletRequest, HttpServletResponse)",
            "only the server forwards to it: a page that does not exist is asked for over HTTP",
            "/error BasicErrorController.error(HttpServletRequest)",
            "as errorHtml, asked for as JSON");
    /** What a page may answer while every service does. */
    private static final Set<Integer> ANSWERED = Set.of(200, 204, 302, 422);

    /** Stored with the secrets, but public: a browser carries it to Google in the address of the consent page. */
    private static final String CLIENT_ID = "youtube.client-id";
    /** Every kind of secret the application stores, with * for an id. */
    private static final Set<String> STORED = Set.of("jellyfin.token", "tmdb.credential", CLIENT_ID,
            "youtube.client-secret", "youtube.refresh-token", "sports.thesportsdb.key", "sports.calendar.*", "workflow.*",
            "device.webos.*.client-key", "device.tizen.*.token", "device.mac.*.client-key",
            "device.androidtv.keystore-password");

    private static final String LOGIN = "canaryLoginPassword4d1f";
    private static final String WRONG_LOGIN = "canaryWrongPassword8a2c";
    private static final String JELLYFIN_PASSWORD = "canaryJellyfinPassword6e3b";
    private static final String CALENDAR_TOKEN = "canaryCalendarToken2b9d";
    private static final String WORKFLOW_HEADER = "canaryWorkflowHeader5c7e";
    private static final String WORKFLOW_URL = "canaryWorkflowSource9f0a";
    private static final String WORKFLOW_TEMPLATE = "canaryWorkflowMedia1e8b";
    private static final String WORKFLOW_VALUE = "canaryWorkflowValue3a6d";
    /** In the query of a link pasted into the page, as in one copied from a media server. */
    private static final String LINK_KEY = "canaryLinkKey7d4e";
    /** In the query and in front of the host of a pinned link. */
    private static final String PIN_KEY = "canaryPinnedKey0c6f";
    private static final String PIN_PASSWORD = "canaryPinnedPassword8e1a";
    /** What is typed into a form, or what a service or a device answers with. */
    private static final List<String> TYPED_OR_ANSWERED = List.of(LOGIN, WRONG_LOGIN, JELLYFIN_PASSWORD, CALENDAR_TOKEN,
            WORKFLOW_HEADER, WORKFLOW_URL, WORKFLOW_TEMPLATE, WORKFLOW_VALUE, LINK_KEY, PIN_KEY, PIN_PASSWORD,
            "argon2id", FakeJellyfinServer.ACCESS_TOKEN, FakeTheSportsDbServer.PERSONAL_KEY, FakeSsapServer.CLIENT_KEY,
            FakeTizenServer.TOKEN, FakeMacServer.CLIENT_KEY,
            // The fake Google's: OAuth client secret, access tokens, device code, Lounge token and session.
            "fixtureClientSecret", "byFixtureAccessToken", "1Ng2mZpLr7eXq3VfTbUdWk9sJcYhRn4oPaGiEl8uBx0MwD",
            "AGdO5p8FixtureLoungeToken", "8A3F2E1D0C9B8A77", "Qm9vYmFy");

    private static final String EPISODE = "3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b";
    private static final String TRACK = "c0ffee00c0ffee00c0ffee00c0ffee01";
    private static final String VIDEO = "aqz-KE-bpKQ";
    private static final String LINK = "http://media.example/song.mp3";
    private static final String LINK_WITH_KEY = LINK + "?api_key=" + LINK_KEY;
    private static final String PIN = "http://andre:" + PIN_PASSWORD + "@media.example/bunny.mp3?api_key=" + PIN_KEY;
    // Home Control tells devices no loopback address; no fake dials this one.
    private static final String JELLYFIN_FOR_DEVICES = "http://jellyfin.test.example:8096";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern WITH_AN_ID =
            Pattern.compile("^(sports\\.calendar|workflow|device\\.(?:webos|tizen|mac))\\.[^.]++");
    private static final Pattern LETTERS_AND_DIGITS = Pattern.compile("[A-Za-z0-9]++");

    private static final String SHIELD = "shield";
    private static final String KITCHEN = "kitchen";
    private static final String SPEAKER = "speaker";
    private static final String SONOS = "sonos";
    private static final String BLUETOOTH = "bluetooth-aa-bb-cc-dd-ee-ff";
    private static final String BLUETOOTH_ADDRESS = "AA:BB:CC:DD:EE:FF";
    // Paired by address, and two pairings at one address are one device.
    private static final String WEBOS_ADDRESS = "127.0.0.1";
    private static final String TIZEN_ADDRESS = "127.0.0.2";
    private static final String MAC_ADDRESS = "127.0.0.3";

    private static FakeSsapServer webos;
    private static FakeTizenServer tizen;
    private static FakeMacServer mac;
    private static FakeRemoteServer shield;
    private static FakeCastReceiver kitchen;
    private static FakeUpnpRenderer speaker;
    private static FakeSonosHousehold household;
    private static FakeSonosPlayer sonos;
    private static FakeJellyfinServer jellyfin;
    private static FakeTmdbServer tmdb;
    private static FakeGoogleServer google;
    private static FakeTheSportsDbServer sportsDb;
    private static FakeCalendarServer calendars;
    private static FakeWorkflowServer workflows;
    private static final FakeBluezClient BLUEZ = new FakeBluezClient();
    private static Path files;

    @TestConfiguration
    static class FakeBluez {
        @Bean
        @Primary
        BluezClient fakeBluezClient() {
            return BLUEZ;
        }
    }

    /** Before the application starts, which reads their ports. */
    @BeforeAll
    static void startFakes() throws Exception {
        webos = new FakeSsapServer(false);
        tizen = new FakeTizenServer(TIZEN_ADDRESS);
        mac = new FakeMacServer("mac-media-center.invalid", MAC_ADDRESS);
        shield = new FakeRemoteServer();
        kitchen = new FakeCastReceiver();
        speaker = new FakeUpnpRenderer();
        household = new FakeSonosHousehold();
        sonos = household.addPlayer("127.0.0.4", "RINCON_000E58A0B1C201400", "Living Room");
        jellyfin = new FakeJellyfinServer();
        tmdb = new FakeTmdbServer();
        google = new FakeGoogleServer();
        sportsDb = new FakeTheSportsDbServer();
        calendars = new FakeCalendarServer();
        workflows = new FakeWorkflowServer();
        BLUEZ.known(BLUETOOTH_ADDRESS, "JBL").paired(true).connected(true).uuids(BluetoothDeviceInfo.A2DP_SINK);
        files = Files.createTempDirectory("secrets-e2e");
        Files.createFile(files.resolve("system_bus_socket"));
        FakeMpvScript.create(files, Map.of(
                "FAKE_MPV_LOG", mpvLog().toString(),
                "FAKE_MPV_DURATION", "600",
                "FAKE_MPV_FAIL_URLS_CONTAINING", LINK_KEY,
                "FAKE_MPV_DEVICES", "pulse/bluez_output.AA_BB_CC_DD_EE_FF.1=JBL"));
    }

    @AfterAll
    static void stopFakes() throws Exception {
        stopDevices();
        jellyfin.close();
        tmdb.close();
        google.close();
        sportsDb.close();
        calendars.close();
        workflows.close();
    }

    private static Path mpvLog() {
        return files.resolve("mpv-log.jsonl");
    }

    private static void stopDevices() throws Exception {
        BLUEZ.unavailable(BluezFailure.BLUEZ_NOT_RUNNING);
        webos.close();
        tizen.close();
        mac.close();
        shield.close();
        kitchen.close();
        speaker.close();
        household.close();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("home-control.data-dir", () -> files.resolve("data").toString());
        registry.add("home-control.bluetooth.enabled", () -> "true");
        registry.add("home-control.bluetooth.dbus-address", () -> "unix:path=" + files.resolve("system_bus_socket"));
        registry.add("home-control.bluetooth.mpv-path", () -> files.resolve("mpv").toString());
        registry.add("home-control.bluetooth.runtime-dir", () -> files.resolve("run").toString());
        registry.add("home-control.bluetooth.poll-interval", () -> "1s");
        registry.add("home-control.bluetooth.player-start-timeout", () -> "20s"); // the player is a JVM of its own
        registry.add("home-control.mac.enabled", () -> "true");
        registry.add("home-control.mac.port", () -> mac.port());
        registry.add("home-control.webos.port", () -> webos.port());
        registry.add("home-control.webos.secure-port", SecretsStayOnTheServerEndToEndTest::closedPort);
        registry.add("home-control.webos.request-timeout", () -> "1s");
        registry.add("home-control.tizen.port", () -> tizen.port());
        registry.add("home-control.tizen.rest-port", () -> tizen.httpPort());
        registry.add("home-control.tizen.dial-port", () -> tizen.httpPort());
        registry.add("home-control.tizen.poll-interval", () -> "1s");
        registry.add("home-control.cast.command-timeout", () -> "2s");
        registry.add("home-control.cast.load-timeout", () -> "2s");
        registry.add("home-control.upnp.poll-interval", () -> "1s");
        registry.add("home-control.upnp.idle-poll-interval", () -> "1s");
        registry.add("home-control.sonos.poll-interval", () -> "1s");
        registry.add("home-control.sonos.idle-poll-interval", () -> "1s");
        registry.add("home-control.jellyfin.startup-timeout", () -> "2s");
        registry.add("home-control.workflows.allow-loopback", () -> "true");
        registry.add("home-control.sports.calendar.allow-loopback", () -> "true");
        registry.add("home-control.sports.thesportsdb.api-base-url", () -> sportsDb.apiBase().toString());
        registry.add("home-control.tmdb.api-base-url", () -> tmdb.apiBase().toString());
        registry.add("home-control.youtube.oauth-base-url", () -> google.base() + "/oauth");
        registry.add("home-control.youtube.api-base-url", () -> google.base() + "/youtube/v3");
        registry.add("home-control.youtube.lounge-base-url", () -> google.base() + "/lounge");
        registry.add("home-control.youtube.thumbnail-base-url", () -> google.base() + "/thumbs");
    }

    @LocalServerPort
    int port;

    @Autowired
    ApplicationContext context;

    @Autowired
    MockMvc mvc;

    @Autowired
    DeviceQueries devices;

    @Autowired
    DeviceEnrollment enrollment;

    @Autowired
    CertificateStore certificates;

    @Autowired
    RailCache rails;

    @Autowired
    SecretStore secrets;

    @Autowired
    ThemeCatalog themes;

    private RecordingBrowser browser;
    private String workflowId;

    private record Item(String source, String id) {
        String query() {
            return "source=" + source + "&item=" + URLEncoder.encode(id, StandardCharsets.UTF_8);
        }
    }

    private record Play(String device, Item item) {
    }

    @Test
    @Timeout(240)
    // One journey, checked at every step: the secrets of all kinds are stored once, for one Spring context.
    @SuppressWarnings("java:S5961")
    void noSecretReachesABrowserOrTheLog(CapturedOutput log) throws Exception {
        browser = new RecordingBrowser(mvc);
        servicesAnswer();
        storeEverySecret();
        addTheOtherDevices();
        assertThat(kindsOf(secrets.names())).isEqualTo(new TreeSet<>(STORED));
        Map<String, String> canaries = canaries();

        HttpClient page = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        try {
            logInOverHttp(page);
            EventStreamReader events = followEvents(page);
            openEveryPage(ANSWERED);

            devicesRefuse(true);
            refusalsNameTheLinkWithoutItsQuery();
            playEverythingEverywhere();
            openEveryPage(ANSWERED);
            devicesRefuse(false);

            secretsTakeTheirRoutes(playEverythingEverywhere(), "\"played\":true");
            devicesGotTheSecrets();
            EventStreamReader whilePlaying = followEvents(page);

            servicesRefuse();
            openEveryPage(Set.of(200, 204, 302, 422, 502));
            playEverythingEverywhere();

            servicesAnswer(); // or no play gets as far as a device
            stopDevices();
            await().atMost(Duration.ofSeconds(30)).until(() -> deviceIds().noneMatch(id -> devices.state(id).connected()));
            secretsTakeTheirRoutes(playEverythingEverywhere(), "\"played\":false");
            openEveryPage(ANSWERED);

            for (EventStreamReader stream : List.of(events, whilePlaying)) {
                String followed = String.join("\n", stream.lines());
                assertThat(followed).contains("event:state", "event:rail", "song.mp3");
                browser.alsoReceived("GET /events", followed);
            }
        } finally {
            page.shutdownNow();
            deviceIds().toList().forEach(enrollment::forget);
        }

        canaries.forEach((secret, canary) -> {
            assertThat(browser.received()).as(secret + " in what a browser received")
                    .filteredOn(received -> received.text().contains(canary)).isEmpty();
            assertThat(log.getAll().lines()).as(secret + " in the log")
                    .filteredOn(line -> line.contains(canary)).isEmpty();
        });
    }

    // --- what is stored ---------------------------------------------------------------------

    /** Stores one secret of every kind as a household does, after a form of the same kind that is refused. */
    private void storeEverySecret() throws Exception {
        jellyfin.respondJson("POST", "/Users/AuthenticateByName", 401, "{\"refused\":\"" + JELLYFIN_PASSWORD + "\"}");
        assertThat(refusal("jellyfinError", "/setup/sources/jellyfin", jellyfinForm())).isNotBlank();
        jellyfin.withConnectableServer();
        browser.submit("/setup/sources/jellyfin", jellyfinForm());
        assertThat(secrets.login()).isPresent();
        browser.submit("/setup/password", Map.of("current", WRONG_LOGIN, "password", LOGIN, "confirmation", LOGIN));
        browser.submit("/setup/password/remove", Map.of("current", WRONG_LOGIN));

        browser.submit("/setup/sources/tmdb", Map.of("credential", WRONG_LOGIN));
        browser.submit("/setup/sources/tmdb", Map.of("credential", FakeTmdbServer.READ_TOKEN));
        // TMDB's rail lists what the household's streaming services have.
        browser.submit("/setup/sources/preferences/locale",
                Map.of("locale", "de-DE", "region", "DE", "providers", "netflix"));

        browser.submit("/setup/sources/youtube/connect", Map.of("clientId", "x", "clientSecret", WRONG_LOGIN));
        browser.submit("/setup/sources/youtube/connect", Map.of("clientSecret", "GOCSPX-fixtureClientSecret",
                "clientId", "123456789012-abc123def456.apps.googleusercontent.com"));
        await().atMost(Duration.ofSeconds(10)).until(() ->
                browser.open("/setup/sources/youtube/authorization").getResponse().getHeader("HX-Refresh") != null);

        browser.submit("/setup/sources/sports/calendars", Map.of("url", calendar("gone.ics"), "label", ""));
        browser.submit("/setup/sources/sports/calendars", Map.of("url", calendar("league.ics"), "label", ""));
        browser.submit("/setup/sources/sports/competitions", Map.of("leagueId", "4331"));
        browser.submit("/setup/sources/sports/thesportsdb/key", Map.of("key", WRONG_LOGIN + "!"));
        browser.submit("/setup/sources/sports/thesportsdb/key", Map.of("key", FakeTheSportsDbServer.PERSONAL_KEY));

        Map<String, String> workflow = new LinkedHashMap<>(workflowForm());
        workflow.put("mimeType", "not a type");
        assertThat(browser.submit("/setup/workflows", workflow).getResponse().getRedirectedUrl()).isNull();
        String editor = browser.submit("/setup/workflows", workflowForm()).getResponse().getRedirectedUrl();
        assertThat(editor).startsWith("/setup/workflows/");
        workflowId = editor.substring("/setup/workflows/".length());
        assertThat(RecordingBrowser.body(browser.submit(editor + "/test", Map.of("expectedRevision", "1"))))
                .contains("Masked media address");

        assertThat(refusal("pinnedError", "/setup/sources/pinned", Map.of("url", "ftp://nas/?key=" + PIN_KEY)))
                .isNotBlank();
        browser.submit("/setup/sources/pinned", Map.of("url", PIN, "title", "Bunny radio"));

        pair("webos", WEBOS_ADDRESS, "LG");
        pair("tizen", TIZEN_ADDRESS, "Samsung");
        pair("mac", MAC_ADDRESS, "Mac");
    }

    private static Map<String, String> jellyfinForm() {
        return Map.of("serverUrl", jellyfin.url().toString(), "deviceServerUrl", JELLYFIN_FOR_DEVICES,
                "mode", "password", "userName", "andre", "password", JELLYFIN_PASSWORD,
                "loginPassword", LOGIN, "loginPasswordConfirmation", LOGIN);
    }

    private static String calendar(String file) {
        return calendars.url("/private/" + CALENDAR_TOKEN + "/" + file).toString();
    }

    private static Map<String, String> workflowForm() {
        return Map.ofEntries(Map.entry("name", "News"), Map.entry("title", "News"), Map.entry("enabled", "true"),
                Map.entry("mode", "SINGLE"), Map.entry("kind", "VIDEO"), Map.entry("mimeType", "video/mp4"),
                Map.entry("calls[0].name", "main"), Map.entry("calls[0].scope", "SHARED"),
                Map.entry("calls[0].urlMode", "REPLACE"),
                Map.entry("calls[0].url", workflows.url("/feed?key=" + WORKFLOW_URL).toString()),
                Map.entry("calls[0].headersMode", "REPLACE"), Map.entry("calls[0].headers[0].name", "Authorization"),
                Map.entry("calls[0].headers[0].value", WORKFLOW_HEADER),
                Map.entry("calls[0].variables[0].name", "C"), Map.entry("calls[0].variables[0].pointer", "/auth/token"),
                Map.entry("calls[0].variables[0].sensitive", "true"),
                Map.entry("calls[0].variables[1].name", "A"), Map.entry("calls[0].variables[1].pointer", "/id"),
                Map.entry("templateMode", "REPLACE"),
                Map.entry("template", workflows.url("/media/" + WORKFLOW_TEMPLATE) + "?id={A}&token={C}"));
    }

    /** Pairs over the setup page, with a device that accepts, and waits until it is connected. */
    private void pair(String adapter, String address, String name) throws Exception {
        assertThat(browser.submit("/setup/prompt-pair", Map.of("adapter", adapter, "host", address, "name", name))
                .getResponse().getRedirectedUrl()).as(adapter).startsWith("/?device=");
    }

    /** The devices without a key of their own, and the Android TV, whose certificate has a stored password. */
    private void addTheOtherDevices() throws Exception {
        certificates.save(SHIELD, TestCredentials.clientCertificate());
        enrollment.adopt(AndroidTvSettings.device(SHIELD, "Shield", "127.0.0.1", shield.port(), null, Instant.now()));
        kitchen.appSpeaks("F007D354", JellyfinCastMessages.NAMESPACE);
        kitchen.appSpeaks(YouTubeLoungeRouteExecutor.RECEIVER_APP_ID, YouTubeLoungeRouteExecutor.MDX_NAMESPACE);
        kitchen.answerCustom(YouTubeLoungeRouteExecutor.MDX_NAMESPACE,
                (ObjectNode) JSON.readTree(FakeGoogleServer.fixture("cast-mdx-session-status.json")));
        enrollment.adopt(new Device(KITCHEN, "Kitchen", DeviceKind.CAST, "127.0.0.1",
                Map.of("cast", Map.of("port", String.valueOf(kitchen.port()))), Instant.now()));
        enrollment.adopt(speaker.device(SPEAKER));
        enrollment.adopt(sonos.device(SONOS));
        enrollment.adopt(new Device(BLUETOOTH, "JBL", DeviceKind.BLUETOOTH, BLUETOOTH_ADDRESS, Map.of("bluetooth",
                new BluetoothSettings(BLUETOOTH_ADDRESS, FakeBluezClient.ADAPTER, "").toMap()), Instant.now()));
        await().atMost(Duration.ofSeconds(20)).until(() -> deviceIds().count() == 8
                && deviceIds().allMatch(id -> devices.state(id).connected()));
        shield.pushPower(true);
        // VLC and YouTube's Lounge get a secret from Home Control; the Jellyfin app does not.
        browser.submit("/setup/sources/jellyfin/players", Map.of("device", SHIELD, "player", "vlc"));
        browser.submit("/setup/sources/youtube/lounge", Map.of("device", KITCHEN, "enabled", "true"));
    }

    /** What must not reach a browser, by name: every stored secret, and those typed or answered on the way. */
    private Map<String, String> canaries() {
        Map<String, String> canaries = new TreeMap<>();
        TYPED_OR_ANSWERED.forEach(canary -> canaries.put(canary, canary));
        canaries.put("the login's hash", telling(secrets.login().orElseThrow().passwordHash()));
        // A workflow's is a JSON document of the ones above.
        secrets.names().stream().filter(name -> !name.equals(CLIENT_ID) && !name.startsWith("workflow."))
                .forEach(name -> canaries.put(name, telling(secrets.secret(name).orElseThrow())));
        return canaries;
    }

    /** The longest run of letters and digits: found however a page, a JSON answer or a URL escapes the rest. */
    private static String telling(String secret) {
        String longest = LETTERS_AND_DIGITS.matcher(secret).results().map(MatchResult::group)
                .max(Comparator.comparingInt(String::length)).orElse("");
        assertThat(longest).hasSizeGreaterThanOrEqualTo(8);
        return longest;
    }

    private static Set<String> kindsOf(Set<String> names) {
        return names.stream().map(name -> WITH_AN_ID.matcher(name).replaceFirst("$1.*"))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    // --- what the services answer -----------------------------------------------------------

    private static void servicesAnswer() {
        jellyfin.withConnectableServer()
                .respond("GET", "/UserItems/Resume", 200, "resume.json")
                .respond("GET", "/Shows/NextUp", 200, "next-up.json")
                .respond("GET", "/Items/Latest", 200, "latest.json")
                .respond("GET", "/Items", 200, "music-recent.json")
                .respond("GET", "/Sessions", 200, "sessions.json")
                .respond("GET", "/Items/" + EPISODE, 200, "item-episode.json")
                .respond("POST", "/Items/" + EPISODE + "/PlaybackInfo", 200, "playback-info-direct.json")
                .respond("GET", "/Items/" + TRACK, 200, "item-track.json")
                .respond("POST", "/Items/" + TRACK + "/PlaybackInfo", 200, "playback-info-audio.json")
                .respondBytes("GET", "/Items/" + EPISODE + "/Images/Primary", 200, "image/jpeg", new byte[]{1, 2, 3});
        tmdb.withStandardResponses();
        google.oauthApproves().youtubeLibrary().thumbnails().loungeAccepts();
        google.respond("POST", "/oauth/device/code", FakeGoogleServer.Canned.json(200,
                FakeGoogleServer.fixture("oauth-device-code.json").replace("\"interval\": 5", "\"interval\": 1")));
        google.respond("GET", "/youtube/v3/search", FakeGoogleServer.Canned.fixture(200, "search-videos.json"));
        sportsDb.withStandardResponses();
        DateTimeFormatter utc = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
        calendars.respond("/private/" + CALENDAR_TOKEN + "/league.ics", 200, "text/calendar", """
                BEGIN:VCALENDAR
                VERSION:2.0
                X-WR-CALNAME:E2E league
                BEGIN:VEVENT
                UID:live@fixtures.example
                DTSTART:%s
                DTEND:%s
                SUMMARY:Calendar Live Match
                END:VEVENT
                END:VCALENDAR
                """.formatted(utc.format(Instant.now().minus(Duration.ofMinutes(30))),
                utc.format(Instant.now().plus(Duration.ofMinutes(90)))).replace("\n", "\r\n"));
        workflows.respond("/feed", 200, "{\"id\":\"news\",\"auth\":{\"token\":\"" + WORKFLOW_VALUE + "\"}}");
    }

    /** Every service fails, and its error repeats the credential it was sent, as a proxy's error page may. */
    private void servicesRefuse() throws Exception {
        String jellyfinError = "{\"error\":\"no access for token " + FakeJellyfinServer.ACCESS_TOKEN + "\"}";
        for (String path : List.of("/UserItems/Resume", "/Shows/NextUp", "/Items/Latest", "/Items", "/Sessions",
                "/Items/" + EPISODE, "/Items/" + TRACK, "/Items/" + EPISODE + "/Images/Primary", "/System/Info/Public",
                "/Users/" + FakeJellyfinServer.USER_ID)) {
            jellyfin.respondJson("GET", path, 500, jellyfinError);
        }
        String tmdbError = "{\"status_code\":7,\"status_message\":\"Invalid key: " + FakeTmdbServer.READ_TOKEN + "\"}";
        for (String path : List.of("/3/authentication", "/3/configuration", "/3/search/multi", "/3/trending/all/week")) {
            tmdb.respondJson("GET", path, 401, tmdbError);
        }
        FakeGoogleServer.Canned googleError = FakeGoogleServer.Canned.json(403,
                "{\"error\":{\"code\":403,\"message\":\"no access for ya29.a0AfB_byFixtureAccessTokenGranted0001\"}}");
        for (String path : List.of("channels", "subscriptions", "playlists", "playlistItems", "search", "videos")) {
            google.respond("GET", "/youtube/v3/" + path, googleError);
        }
        google.respond("POST", "/lounge/bc/bind", FakeGoogleServer.Canned.json(401, "AGdO5p8FixtureLoungeToken-xYz0123456789"));
        calendars.respond("/private/" + CALENDAR_TOKEN + "/broken.ics", 500, "text/plain", calendar("broken.ics"));
        sportsDb.close(); // the key is in the path of its address
        workflows.respond("/feed", 503, "{\"refused\":\"" + WORKFLOW_HEADER + "\"}");

        for (String path : railPaths()) {
            browser.submit(path + "/refresh", Map.of());
        }
        // The other sources keep what they read a while longer; the forms below ask them again.
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(rails.peek())
                .filteredOn(rail -> rail.status() == RailStatus.FAILED).extracting(RailSnapshot::sourceId)
                .contains("jellyfin", "tmdb"));
        assertThat(refusal("jellyfinError", "/setup/sources/jellyfin/test", Map.of())).isNotBlank();
        assertThat(refusal("tmdbError", "/setup/sources/tmdb/test", Map.of())).isNotBlank();
        assertThat(refusal("youtubeError", "/setup/sources/youtube/test", Map.of())).isNotBlank();
        assertThat(refusal("youtubeError", "/setup/sources/youtube/playlists/load", Map.of())).isNotBlank();
        assertThat(refusal("sportsError", "/setup/sources/sports/thesportsdb/search",
                Map.of("country", "England", "sport", "Soccer"))).isNotBlank();
        assertThat(refusal("sportsError", "/setup/sources/sports/calendars",
                Map.of("url", calendar("broken.ics"), "label", ""))).isNotBlank();
        browser.submit("/setup/workflows/" + workflowId + "/test", Map.of("expectedRevision", "1"));
        browser.submit("/search/results/youtube", Map.of("q", "another"));
    }

    /** The error a refused form leaves for the page it redirects to. */
    private String refusal(String attribute, String path, Map<String, String> form) throws Exception {
        return (String) browser.submit(path, form).getFlashMap().get(attribute);
    }

    // --- the pages --------------------------------------------------------------------------

    /** For every GET mapping but the {@link #EXCUSED}, the addresses of its pages that show anything different. */
    private Map<String, Supplier<Stream<String>>> pages() {
        Map<String, Supplier<Stream<String>>> pages = new LinkedHashMap<>();
        pages.put("/", () -> deviceIds().map(id -> "/?device=" + id));
        pages.put("/remote/{id}", () -> deviceIds().map(id -> "/remote/" + id));
        pages.put("/devices/{id}/route", () -> itemsOnDevices("route"));
        pages.put("/devices/{id}/route-preview", () -> itemsOnDevices("route-preview"));
        pages.put("/rails", () -> Stream.of("/rails"));
        pages.put("/rails/{sourceId}/{railId}", () -> railPaths().stream());
        pages.put("/search/results", () -> Stream.of("/search/results?q=bunny"));
        pages.put("/search/results/{sourceId}", () -> Stream.of("jellyfin", "tmdb", "youtube", "sports", "pinned")
                .map(source -> "/search/results/" + source + "?q=bunny"));
        pages.put("/setup", () -> Stream.of("/setup"));
        pages.put("/setup/workflows/new", () -> Stream.of("/setup/workflows/new"));
        pages.put("/setup/workflows/{id}", () -> Stream.of("/setup/workflows/" + workflowId));
        pages.put("/setup/sources/jellyfin/sessions", () -> Stream.of("/setup/sources/jellyfin/sessions"));
        pages.put("/setup/sources/youtube/authorization", () -> Stream.of("/setup/sources/youtube/authorization"));
        pages.put("/setup/sources/youtube/callback", () -> Stream.of("state=none&code=none", "error=access_denied")
                .map(query -> "/setup/sources/youtube/callback?" + query));
        pages.put("/sources/jellyfin/images/{itemId}/{type}", () ->
                Stream.of("/sources/jellyfin/images/" + EPISODE + "/Primary"));
        pages.put("/sources/youtube/thumbnails/{videoId}", () -> Stream.of("/sources/youtube/thumbnails/" + VIDEO));
        pages.put("/setup/appearance", () -> Stream.of("/setup/appearance"));
        pages.put(ThemeViewAdvice.RECOVERY, () -> Stream.of(ThemeViewAdvice.RECOVERY));
        pages.put("/setup/appearance/{id}/export", () ->
                themes.themes().stream().map(theme -> "/setup/appearance/" + theme.id() + "/export"));
        pages.put("/themes/catalog.json", () -> Stream.of("/themes/catalog.json"));
        pages.put("/themes/catalog.js", () -> Stream.of("/themes/catalog.js"));
        pages.put("/themes/packages/**", () -> themes.themes().stream().map(ThemeDescriptor::stylesheet));
        for (String path : List.of("/login", "/session", "/health", "/offline.html", "/manifest.webmanifest")) {
            pages.put(path, () -> Stream.of(path));
        }
        pages.put("/icons/{name}.png", () -> Stream.of("/icons/icon-192.png"));
        return pages;
    }

    /** Fails for a GET mapping that neither answered one of the {@link #pages} nor is {@link #EXCUSED}. */
    private void openEveryPage(Set<Integer> expected) throws Exception {
        await().atMost(Duration.ofSeconds(20)).until(() ->
                rails.snapshots().stream().noneMatch(rail -> rail.status() == RailStatus.LOADING));
        Set<String> answered = new TreeSet<>(EXCUSED.keySet());
        for (Map.Entry<String, Supplier<Stream<String>>> page : pages().entrySet()) {
            List<String> paths = page.getValue().get().toList();
            assertThat(paths).as(page.getKey()).isNotEmpty();
            for (String path : paths) {
                MvcResult opened = browser.open(path);
                assertThat(opened.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))
                        .as(path).isEqualTo(page.getKey());
                assertThat(opened.getResponse().getStatus()).as(path).isIn(expected);
                answered.add(mapping(page.getKey(), (HandlerMethod) opened.getHandler()));
            }
        }
        assertThat(answered).as("GET mappings that pages() opens or EXCUSED names")
                .containsExactlyInAnyOrderElementsOf(getMappings());
        browser.submit("/search/results/youtube", Map.of("q", "bunny"));
    }

    private Set<String> getMappings() {
        return context.getBeansOfType(RequestMappingHandlerMapping.class).values().stream()
                .flatMap(mappings -> mappings.getHandlerMethods().entrySet().stream())
                .filter(mapped -> answersGet(mapped.getKey().getMethodsCondition().getMethods()))
                .flatMap(mapped -> mapped.getKey().getPatternValues().stream()
                        .map(pattern -> mapping(pattern, mapped.getValue())))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static boolean answersGet(Set<RequestMethod> methods) {
        return methods.isEmpty() || methods.contains(RequestMethod.GET);
    }

    /** A path and what handles it: parameters, headers or the answer's type choose between the handlers of one path. */
    private static String mapping(String pattern, HandlerMethod handler) {
        Method method = handler.getMethod();
        return pattern + " " + method.getDeclaringClass().getSimpleName() + "." + method.getName()
                + Stream.of(method.getParameterTypes()).map(Class::getSimpleName)
                .collect(Collectors.joining(", ", "(", ")"));
    }

    private Stream<String> deviceIds() {
        return devices.devices().stream().map(Device::id);
    }

    private List<String> railPaths() {
        return rails.snapshots().stream().map(rail -> "/rails/" + rail.sourceId() + "/" + rail.railId()).toList();
    }

    private Stream<String> itemsOnDevices(String page) {
        return deviceIds().flatMap(id -> items().map(item -> "/devices/" + id + "/" + page + "?" + item.query()));
    }

    /** One or two items of each source, as its rails have them. */
    private Stream<Item> items() {
        Map<String, Item> firstOfEach = new LinkedHashMap<>();
        rails.snapshots().stream().filter(RailSnapshot::hasItems).forEach(rail ->
                firstOfEach.putIfAbsent(rail.sourceId(), new Item(rail.sourceId(), rail.items().getFirst().id())));
        assertThat(firstOfEach).containsOnlyKeys("jellyfin", "tmdb", "youtube", "sports", "pinned", "workflows");
        Stream<Item> withFixtures = Stream.of(
                new Item("jellyfin", EPISODE), new Item("jellyfin", TRACK), new Item("youtube", VIDEO));
        return Stream.concat(withFixtures, firstOfEach.values().stream()).distinct();
    }

    /** An event stream needs a real connection. Tries a wrong password first, and asks for a page that does not exist. */
    private void logInOverHttp(HttpClient page) throws Exception {
        for (Map.Entry<String, Integer> login : List.of(Map.entry(WRONG_LOGIN, 401), Map.entry(LOGIN, 302))) {
            HttpResponse<String> answer = page.send(HttpRequest.newBuilder(http("/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("password=" + login.getKey())).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(answer.statusCode()).isEqualTo(login.getValue());
            browser.alsoReceived("POST /login", answer.headers().map() + "\n" + answer.body());
        }
        for (String accept : List.of("text/html", "application/json")) {
            HttpResponse<String> missing = page.send(HttpRequest.newBuilder(http("/no-such-page?key=" + LINK_KEY))
                    .header("Accept", accept).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(missing.statusCode()).isEqualTo(404);
            browser.alsoReceived("GET /no-such-page", missing.headers().map() + "\n" + missing.body());
        }
    }

    private EventStreamReader followEvents(HttpClient page) throws Exception {
        HttpResponse<Stream<String>> events = page.send(HttpRequest.newBuilder(http("/events"))
                .header("Accept", "text/event-stream").build(), HttpResponse.BodyHandlers.ofLines());
        assertThat(events.statusCode()).isEqualTo(200);
        return new EventStreamReader(events);
    }

    private URI http(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    // --- the plays --------------------------------------------------------------------------

    /** Devices that refuse a stream repeat the link they were sent, as real ones do, or do not answer. */
    private static void devicesRefuse(boolean refuse) {
        speaker.refuseStreams(refuse);
        sonos.refuseStreams(refuse);
        kitchen.refuseLoads(refuse);
        if (refuse) {
            webos.ignoreRequests(SsapUris.OPEN);
        } else {
            webos.answerRequests(SsapUris.OPEN);
        }
    }

    /**
     * The device's words name the link, or Home Control's do. What the browser gets is the link without its query: the
     * test sees the devices' words arrive, not just the key's absence.
     */
    private void refusalsNameTheLinkWithoutItsQuery() throws Exception {
        speaker.playElsewhere(LINK_WITH_KEY, "NOT_IMPLEMENTED"); // another app's link, and a speaker that tells no title
        await().atMost(Duration.ofSeconds(10)).until(() -> devices.state(SPEAKER).nowPlaying() != null);

        assertThat(play(SPEAKER, LINK_WITH_KEY)).contains("Resource not found: " + LINK + "?…");
        assertThat(play(SONOS, LINK_WITH_KEY)).contains("Resource not found: " + LINK + "?…");
        assertThat(play(KITCHEN, LINK_WITH_KEY)).contains("LOAD_FAILED: cannot load " + LINK + "?…");
        assertThat(play(deviceIds().filter(id -> id.startsWith("webos")).findFirst().orElseThrow(), LINK_WITH_KEY))
                .contains("open " + LINK + "?…");
        assertThat(play(BLUETOOTH, LINK_WITH_KEY)).contains("could not play the stream");
    }

    /** What each play of an item answered. */
    private Map<Play, String> playEverythingEverywhere() throws Exception {
        Map<Play, String> answers = new LinkedHashMap<>();
        for (String id : deviceIds().toList()) {
            for (Item item : items().toList()) {
                answers.put(new Play(id, item), RecordingBrowser.body(browser.submit("/devices/" + id + "/play-attempt",
                        Map.of("source", item.source(), "item", item.id()))));
            }
            play(id, LINK_WITH_KEY);
        }
        return answers;
    }

    /**
     * The plays that hand a device a secret of Home Control's own chose the route that carries it. Without this the
     * search for the secrets would pass on plays that never had one.
     */
    private void secretsTakeTheirRoutes(Map<Play, String> answers, String outcome) {
        Item episode = new Item("jellyfin", EPISODE);
        Item track = new Item("jellyfin", TRACK);
        Map<Play, String> routes = Map.of(
                new Play(SHIELD, episode), "jellyfin-vlc",
                new Play(KITCHEN, episode), "cast-message:F007D354",
                new Play(KITCHEN, new Item("youtube", VIDEO)), "youtube-lounge",
                new Play(KITCHEN, new Item("workflows", workflowId)), "workflow-cast",
                new Play(SPEAKER, track), "render",
                new Play(SONOS, track), "render",
                new Play(BLUETOOTH, track), "local-audio");
        routes.forEach((play, route) ->
                assertThat(answers.get(play)).as("%s", play).contains("\"key\":\"" + route + "\"", outcome));
    }

    private static void devicesGotTheSecrets() throws Exception {
        String token = FakeJellyfinServer.ACCESS_TOKEN;
        await("VLC's link").atMost(Duration.ofSeconds(10))
                .until(shield::nextAppLink, link -> link != null && link.contains(token));
        assertThat(kitchen.received(JellyfinCastMessages.NAMESPACE, "")).as("the Jellyfin receiver's messages")
                .anyMatch(message -> message.payload().path("accessToken").asString("").equals(token));
        assertThat(kitchen.received(CastNamespaces.MEDIA, "LOAD")).as("what the default receiver loads")
                .extracting(load -> load.payload().path("media").path("contentId").asString(""))
                .contains(PIN).anyMatch(address -> address.contains(WORKFLOW_VALUE));
        assertThat(google.requests("/lounge/bc/bind")).as("the YouTube Lounge")
                .anyMatch(bind -> bind.query().toString().contains("AGdO5p8FixtureLoungeToken"));
        for (FakeUpnpRenderer renderer : List.of(speaker, sonos)) {
            assertThat(renderer.calls("SetAVTransportURI")).as("a speaker's streams")
                    .extracting(call -> call.argument("CurrentURI"))
                    .contains(PIN).anyMatch(address -> address.contains(token));
        }
        assertThat(FakeMpvScript.log(mpvLog())).as("the player of a Bluetooth speaker")
                .anyMatch(line -> line.toString().contains(token));
    }

    private String play(String id, String link) throws Exception {
        return RecordingBrowser.body(browser.submit("/devices/" + id + "/play", Map.of("uri", link)));
    }

    private static int closedPort() {
        try {
            return FakeWebSocketServer.closedPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
