package dev.andre.homecontrol.web;

import dev.andre.homecontrol.adapters.mac.protocol.FakeMacServer;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.sources.jellyfin.FakeJellyfinServer;
import dev.andre.homecontrol.sources.jellyfin.JellyfinSettings;
import dev.andre.homecontrol.sources.jellyfin.JellyfinSetupService;
import dev.andre.homecontrol.testsupport.Fixtures;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.CookieManager;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A Mac Media Center through the whole application with real sockets: prompt pairing by address on the setup page,
 * the pinned certificate, keys, a link, mirrored state, the Mac forgetting the pairing, pairing again and forgetting.
 * The module is off by default, so this is the only test of its wiring.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MacEndToEndTest {

    static final FakeMacServer MAC;
    static final Path DATA;
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final String PAIR_FORM = "adapter=mac&host=127.0.0.1&name=Living%20Room%20Mac";
    /** The episode {@code resume.json} lists first, with a resume position. */
    static final String EPISODE = "3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b";
    /** The Mac's Jellyfin app, as it announces itself, and its session once Jellyfin lists one. */
    static final String MAC_APP = "e1d2c3b4a5968778695a4b3c2d1e0f9a";
    static final String MAC_SESSION = "5a6b7c8d9e0f4a1b8c2d3e4f5a6b7c8d";
    static final String LOGIN_PASSWORD = "household password";
    // Home Control tells devices no loopback address, so the fake server, which listens on 127.0.0.1, is given another
    // one for them. Home Control itself never dials it.
    static final String ADDRESS_FOR_DEVICES = "http://jellyfin.test.example:8096";

    static {
        try {
            MAC = new FakeMacServer();
            DATA = Files.createTempDirectory("mac-e2e");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("home-control.data-dir", DATA::toString);
        registry.add("home-control.mac.enabled", () -> "true");
        registry.add("home-control.mac.port", MAC::port);
        registry.add("home-control.mac.reconnect-max-delay", () -> "1s");
        // Step 8 drops the connection with a FIN only. When the JDK WebSocket loses that end of stream, the liveness
        // ping notices within a liveness interval and a request timeout.
        registry.add("home-control.mac.liveness-interval", () -> "1s");
        registry.add("home-control.mac.request-timeout", () -> "2s");
        registry.add("home-control.mac.pairing-timeout", () -> "5s");
    }

    @AfterAll
    static void stopFakes() {
        MAC.close();
    }

    @LocalServerPort
    int port;

    @Autowired
    DeviceQueries devices;

    @Autowired
    DeviceRegistry registry;

    @Autowired
    DeviceSecrets deviceSecrets;

    @Autowired
    JellyfinSetupService jellyfinSetup;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String form) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private void awaitStatus(String id, DeviceStatus status) {
        awaitStatus(id, status, Duration.ofSeconds(10));
    }

    private void awaitStatus(String id, DeviceStatus status, Duration atMost) {
        await().atMost(atMost).until(() -> devices.state(id).status() == status);
    }

    /** The device id at the end of a pairing redirect's {@code Location}, {@code …/?device=<id>}. */
    private static String pairedId(HttpResponse<String> paired) {
        assertThat(paired.statusCode()).isEqualTo(302);
        String location = paired.headers().firstValue("Location").orElseThrow();
        assertThat(location).contains("/?device=");
        return location.substring(location.lastIndexOf("/?device=") + "/?device=".length());
    }

    /**
     * The next message of {@code type} the fake Mac received, noting on the way whether a row it was sent carried
     * {@code item}. Null after the fake's wait.
     */
    private static JsonNode nextOf(String type, AtomicBoolean rowsCarryItem, String item) throws InterruptedException {
        while (true) {
            JsonNode message = MAC.nextFeedOrAnswer();
            noteRows(message, rowsCarryItem, item);
            if (message == null || type.equals(message.path("type").asString(""))) {
                return message;
            }
        }
    }

    private static void noteRows(JsonNode message, AtomicBoolean rowsCarryItem, String item) {
        if (message != null && message.path("type").asString("").startsWith("feed.")
                && message.toString().contains(item)) {
            rowsCarryItem.set(true);
        }
    }

    private static JsonNode fixture(String name) throws IOException {
        return JSON.readTree(Fixtures.read("mac/v1/" + name));
    }

    /**
     * Connects the fake Jellyfin as Setup's form does, with the address for devices; this sets the login password.
     * What the fake Mac received before is dropped, so a row it is sent after this is one of this journey's.
     */
    private void connectJellyfin(HttpClient browser, FakeJellyfinServer jellyfin) throws Exception {
        MAC.forgetFeedAndAnswers();
        String connectForm = "serverUrl=" + encode(jellyfin.url().toString())
                + "&deviceServerUrl=" + encode(ADDRESS_FOR_DEVICES) + "&mode=password&userName=andre"
                + "&password=" + encode("user password") + "&loginPassword=" + encode(LOGIN_PASSWORD)
                + "&loginPasswordConfirmation=" + encode(LOGIN_PASSWORD);
        assertThat(browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                                + "/setup/sources/jellyfin"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(connectForm)).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(302);
    }

    /**
     * The Mac listed jellyfin.v1 and is told the server, by the address devices use. The rows of the newly connected
     * Jellyfin may come before that, so {@code tileSent} notes on the way whether one carried the episode.
     */
    private static void assertToldTheServer(AtomicBoolean tileSent) throws InterruptedException {
        assertThat(MAC.lastHelloFeatures()).contains("jellyfin.v1");
        JsonNode server = nextOf("jellyfin", tileSent, EPISODE);
        assertThat(server).isNotNull();
        assertThat(server.path("serverUrl").asString()).isEqualTo(ADDRESS_FOR_DEVICES);
        assertThat(server.path("serverId").asString()).isEqualTo(FakeJellyfinServer.SERVER_ID);
        assertThat(server.path("userId").asString()).isEqualTo(FakeJellyfinServer.USER_ID);
    }

    /** The Mac's Jellyfin app announces itself and is linked to the Mac {@code id}. */
    private void announceTheApp(String id) {
        MAC.pushRaw("{\"type\":\"jellyfinClient\",\"deviceId\":\"" + MAC_APP + "\",\"userId\":\""
                + FakeJellyfinServer.USER_ID + "\"}");
        await().atMost(Duration.ofSeconds(10)).until(() -> MAC_APP.equals(jellyfinSetup.settings()
                .map(JellyfinSettings::sessionLinks).map(links -> links.get(id)).orElse(null)));
    }

    /**
     * What Jellyfin's {@code GET /Sessions} lists once the Mac's app is open: its session, at an address and under a
     * name that are not the Mac's.
     */
    private static String theAppsSession() {
        return """
                [{"Id":"%s","UserId":"%s","UserName":"andre","Client":"Jellyfin Web","DeviceName":"Safari",
                  "DeviceId":"%s","RemoteEndPoint":"10.9.9.9","IsActive":true,"SupportsMediaControl":true,
                  "SupportsRemoteControl":true,"LastActivityDate":"2026-12-13T09:00:00.0000000Z",
                  "ServerId":"%s"}]""".formatted(MAC_SESSION, FakeJellyfinServer.USER_ID, MAC_APP,
                FakeJellyfinServer.SERVER_ID);
    }

    /**
     * Waits until the Mac was sent a row carrying the episode, as {@code tileSent} notes. Connecting Jellyfin sends its
     * rows at once: no dashboard asks for them, and the rail cache's timer is off in tests.
     */
    private static void awaitTheTile(AtomicBoolean tileSent) throws InterruptedException {
        while (!tileSent.get()) {
            JsonNode message = MAC.nextFeedOrAnswer();
            assertThat(message).as("the Mac was sent the tile's row").isNotNull();
            noteRows(message, tileSent, EPISODE);
        }
    }

    /** Forgets the device {@code id} on the setup page, as the signed-in {@code browser}. */
    private HttpResponse<String> forget(HttpClient browser, String id) throws Exception {
        return browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/setup/forget"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("id=" + encode(id))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** Leaves the application as the other journeys expect it: no Mac, no Jellyfin, no login password. */
    private void cleanUp(HttpClient browser, String id) throws Exception {
        if (id != null) {
            forget(browser, id);
        }
        browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/setup/sources/jellyfin/disconnect"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/setup/password/remove"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("current=" + encode(LOGIN_PASSWORD))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** {@code preview} answers the preview {@code id}: playable here, through the Jellyfin app's session. */
    private static void assertPlayableThroughTheSession(JsonNode preview, int id) {
        assertThat(preview).as("the answer to preview %d", id).isNotNull();
        assertThat(preview.path("id").asInt()).isEqualTo(id);
        assertThat(preview.path("playable").asString()).isEqualTo("yes");
        assertThat(preview.path("route").asString()).isEqualTo("jellyfin-session");
    }

    /** The messages the fake Mac received, up to and including the next of {@code type}. */
    private static List<JsonNode> upTo(String type) throws InterruptedException {
        List<JsonNode> messages = new ArrayList<>();
        do {
            JsonNode message = MAC.nextFeedOrAnswer();
            assertThat(message).as("a %s", type).isNotNull();
            messages.add(message);
        } while (!type.equals(messages.getLast().path("type").asString("")));
        return messages;
    }

    /** The commands the fake Mac received before {@code last}, which is the next one after them. */
    private static List<JsonNode> commandsBefore(JsonNode last) throws InterruptedException {
        List<JsonNode> before = new ArrayList<>();
        JsonNode command = MAC.nextCommand();
        while (!last.equals(command)) {
            assertThat(command).as("the command %s", last).isNotNull();
            before.add(command);
            command = MAC.nextCommand();
        }
        return before;
    }

    /** The resume position {@code resume.json} gives the episode, in ticks. */
    private static long episodeResumeTicks() {
        return JSON.readTree(FakeJellyfinServer.fixture("resume.json")).path("Items").valueStream()
                .filter(item -> EPISODE.equals(item.path("Id").asString(""))).findFirst().orElseThrow()
                .path("UserData").path("PlaybackPositionTicks").asLong();
    }

    // One journey (pair, control, unpair, pair again, forget); each step needs the state the previous one left behind.
    @SuppressWarnings("java:S5961")
    @Test
    void pairsControlsAndRepairsAMac() throws Exception {
        // 1. The module is on: the setup page offers the Mac for pairing by address, with its instructions.
        assertThat(get("/setup").body()).contains("<option value=\"mac\">Mac Media Center</option>",
                "Mac Media Center: The Mac asks whether to allow Home Control. Press OK on its remote within 5 seconds.");

        // 2. Pairing accepts the prompt on the Mac and opens the dashboard for it.
        String id = pairedId(post("/setup/prompt-pair", PAIR_FORM));
        assertThat(id).isNotBlank();

        // 3. Registered with a key reference and the pinned certificate; the client key is a device secret.
        Device device = registry.findById(id).orElseThrow();
        assertThat(device.kind()).isEqualTo(DeviceKind.MAC);
        assertThat(device.name()).isEqualTo("Living Room Mac");
        Map<String, String> settings = device.adapterSettings("mac");
        assertThat(settings).containsOnlyKeys("keyRef", "certificateFingerprint")
                .containsEntry("certificateFingerprint", MAC.fingerprint());
        String secret = "device.mac." + settings.get("keyRef") + ".client-key";
        assertThat(deviceSecrets.deviceSecret(secret)).contains(FakeMacServer.CLIENT_KEY);

        // 4. Connected over the pinned wss connection.
        awaitStatus(id, DeviceStatus.CONNECTED);
        assertThat(get("/setup").body()).doesNotContain(FakeMacServer.CLIENT_KEY);

        // 5. A remote key.
        assertThat(post("/devices/" + id + "/key/DPAD_UP", "").statusCode()).isEqualTo(204);
        assertThat(MAC.nextCommand()).isEqualTo(fixture("key.json"));

        // 6. A YouTube link reaches the Mac unchanged; the Mac picks the app.
        HttpResponse<String> play = post("/devices/" + id + "/play",
                "uri=" + encode("https://www.youtube.com/watch?v=aqz-KE-bpKQ"));
        assertThat(play.statusCode()).isEqualTo(200);
        assertThat(play.body()).isEqualTo("Open in the YouTube app");
        assertThat(MAC.nextCommand()).isEqualTo(fixture("open-link.json"));

        // 7. The Mac's state is mirrored.
        MAC.pushState("state-full.json");
        await().atMost(Duration.ofSeconds(10)).until(() -> "youtube".equals(devices.state(id).currentApp()));

        // 8. The Mac forgot this server: the reconnect is rejected, the device is UNPAIRED and refuses keys. A lost
        // drop is noticed by the liveness ping, so the wait covers a liveness interval, a request timeout and backoff.
        MAC.forgetPairings();
        MAC.dropConnections();
        awaitStatus(id, DeviceStatus.UNPAIRED, Duration.ofSeconds(20));
        assertThat(post("/devices/" + id + "/key/HOME", "").statusCode()).isEqualTo(409);

        // 9. Pairing the same Mac again keeps the device, its key reference and its pin, and connects it.
        assertThat(pairedId(post("/setup/prompt-pair", PAIR_FORM))).isEqualTo(id);
        assertThat(registry.findById(id).orElseThrow().adapterSettings("mac")).isEqualTo(settings);
        awaitStatus(id, DeviceStatus.CONNECTED);

        // 10. Pairing again while connected closes the old session's connection before the new session says hello. A
        // re-pair hands out a new key, and the Mac refuses a hello with another key than the welcomed connection's as
        // inUse. The old connection's close is under way before the new session dials, so the new session is welcomed
        // at its first hello: two hellos in all (the pairing prompt and that one), and no inUse refusal and retry.
        MAC.pairLikeTheMac(true);
        try {
            int hellos = MAC.hellos();
            int inUse = MAC.inUseRejections();
            assertThat(pairedId(post("/setup/prompt-pair", PAIR_FORM))).isEqualTo(id);
            await().atMost(Duration.ofSeconds(10)).until(() -> MAC.hellos() >= hellos + 2
                    && devices.state(id).status() == DeviceStatus.CONNECTED && MAC.openConnections() == 1);
            assertThat(MAC.hellos()).isEqualTo(hellos + 2);
            assertThat(MAC.inUseRejections()).isEqualTo(inUse);
            assertThat(deviceSecrets.deviceSecret(secret)).isPresent().get().isNotEqualTo(FakeMacServer.CLIENT_KEY);
        } finally {
            MAC.pairLikeTheMac(false);
        }

        // 11. Forgetting removes the device and its client key, and closes its connection.
        HttpResponse<String> forgotten = post("/setup/forget", "id=" + encode(id));
        assertThat(forgotten.statusCode()).isBetween(300, 399);
        assertThat(registry.findById(id)).isEmpty();
        assertThat(devices.states()).doesNotContainKey(id);
        assertThat(deviceSecrets.deviceSecret(secret)).isEmpty();
        await().atMost(Duration.ofSeconds(10)).until(() -> MAC.openConnections() == 0);
    }

    /**
     * A Mac signs in to Jellyfin and plays a tile: Home Control tells it the server, approves its Quick Connect code,
     * links its Jellyfin app when it announces it, and a play of a Jellyfin tile reaches Jellyfin as PlayNow for that
     * app's session. The fake session's address and name are not the Mac's, so only the link can have matched it.
     * Forgetting the Mac then removes its link.
     */
    @Test
    void aMacSignsInToJellyfinAndPlaysATile() throws Exception {
        HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        AtomicBoolean tileSent = new AtomicBoolean();
        String id = null;
        try (FakeJellyfinServer jellyfin = new FakeJellyfinServer().withConnectableServer()
                .respond("GET", "/UserItems/Resume", 200, "resume.json")
                .respond("GET", "/Sessions", 200, "sessions.json")
                .respondJson("POST", "/QuickConnect/Authorize", 200, "true")
                .respondJson("POST", "/Sessions/" + MAC_SESSION + "/Playing", 204, null)) {
            try {
                // The Mac is paired and connected; connecting Jellyfin then tells it the server. Connecting sets the
                // login password, so pairing comes first.
                id = pairedId(post("/setup/prompt-pair", PAIR_FORM));
                awaitStatus(id, DeviceStatus.CONNECTED);
                connectJellyfin(browser, jellyfin);

                // 1. The Mac listed jellyfin.v1 and is told the server, by the address devices use.
                assertToldTheServer(tileSent);

                // 2. The Mac's Quick Connect code is approved for Home Control's Jellyfin user.
                MAC.pushRaw("{\"type\":\"jellyfinQuickConnect\",\"id\":3,\"code\":\"482913\"}");
                JsonNode approved = nextOf("jellyfinQuickConnectResult", tileSent, EPISODE);
                assertThat(approved).isNotNull();
                assertThat(approved.path("id").asInt()).isEqualTo(3);
                assertThat(approved.path("ok").asBoolean()).isTrue();
                assertThat(jellyfin.last("POST", "/QuickConnect/Authorize").query())
                        .containsEntry("code", "482913").containsEntry("userId", FakeJellyfinServer.USER_ID);

                // 3. The Mac's Jellyfin app announces itself and is linked to the Mac.
                announceTheApp(id);

                // 4. The app's session is open at an address and under a name that are not the Mac's. The tile is one of
                // the rows the Mac was sent; it is playable here and played through the session.
                jellyfin.respondJson("GET", "/Sessions", 200, theAppsSession());
                awaitTheTile(tileSent);
                MAC.pushRaw("{\"type\":\"preview\",\"id\":5,\"source\":\"jellyfin\",\"item\":\"" + EPISODE + "\"}");
                assertPlayableThroughTheSession(nextOf("previewResult", tileSent, EPISODE), 5);

                MAC.pushRaw("{\"type\":\"play\",\"id\":6,\"source\":\"jellyfin\",\"item\":\"" + EPISODE + "\"}");
                JsonNode played = nextOf("playResult", tileSent, EPISODE);
                assertThat(played).isNotNull();
                assertThat(played.path("id").asInt()).isEqualTo(6);
                assertThat(played.path("ok").asBoolean()).isTrue();
                assertThat(played.path("route").asString()).isEqualTo("jellyfin-session");
                assertThat(jellyfin.last("POST", "/Sessions/" + MAC_SESSION + "/Playing").query())
                        .containsEntry("playCommand", "PlayNow").containsEntry("itemIds", EPISODE);

                // 5. Forgetting the Mac removes its link before the page answers; Home Control stays signed in to
                // Jellyfin, and nothing is asked of Jellyfin, so the Mac's own sign-in stays too.
                int logouts = jellyfin.requests("POST", "/Sessions/Logout").size();
                assertThat(forget(browser, id).statusCode()).isEqualTo(302);
                assertThat(jellyfinSetup.settings().orElseThrow().sessionLinks()).doesNotContainKey(id);
                assertThat(jellyfinSetup.connection()).isPresent();
                assertThat(jellyfin.requests("POST", "/Sessions/Logout")).hasSize(logouts);
            } finally {
                cleanUp(browser, id);
            }
        }
    }

    /**
     * A Mac whose Jellyfin app has no session open is played to all the same: Home Control opens Jellyfin on it with
     * the link {@code mmc:jellyfin}, holds the play while Jellyfin comes to the front and its session opens, and then
     * plays the episode there from its resume position. The session's address and name are not the Mac's, so only the
     * link can have matched it.
     */
    @Test
    void aMacWithoutAnOpenSessionIsOpenedAndThenPlayedTo() throws Exception {
        HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        AtomicBoolean tileSent = new AtomicBoolean();
        String id = null;
        try (FakeJellyfinServer jellyfin = new FakeJellyfinServer().withConnectableServer()
                .respond("GET", "/UserItems/Resume", 200, "resume.json")
                .respondJson("GET", "/Sessions", 200, "[]")
                .respondJson("POST", "/Sessions/" + MAC_SESSION + "/Playing", 204, null)) {
            try {
                // 1. The Mac is paired and connected, connecting Jellyfin tells it the server, and its Jellyfin app is
                // linked to it when it announces itself. Jellyfin lists no session.
                id = pairedId(post("/setup/prompt-pair", PAIR_FORM));
                awaitStatus(id, DeviceStatus.CONNECTED);
                connectJellyfin(browser, jellyfin);
                assertToldTheServer(tileSent);
                announceTheApp(id);

                // 2. The Mac's home screen is in front with its display on, as Home Control mirrors it, so the play
                // needs no WAKEUP. The tile is one of the rows the Mac was sent.
                MAC.pushRaw("{\"type\":\"state\",\"currentApp\":\"home\",\"power\":\"on\"}");
                String mac = id;
                await().atMost(Duration.ofSeconds(10)).until(() -> devices.state(mac).powerOn()
                        && "home".equals(devices.state(mac).currentApp()));
                awaitTheTile(tileSent);

                // 3. A preview is answered yes, with the session route, without asking Jellyfin for its sessions.
                int sessionQuestions = jellyfin.requests("GET", "/Sessions").size();
                MAC.pushRaw("{\"type\":\"preview\",\"id\":11,\"source\":\"jellyfin\",\"item\":\"" + EPISODE + "\"}");
                assertPlayableThroughTheSession(MAC.nextFeedOrAnswer("previewResult"), 11);
                assertThat(jellyfin.requests("GET", "/Sessions")).hasSize(sessionQuestions);

                // 4. A play: Jellyfin lists no session for the Mac, so Home Control sends it the link that opens
                // Jellyfin, and holds the answer. A preview sent after the link is answered with no playResult before
                // its answer, which shows that none has come yet without spending the Mac's time on a wait.
                JsonNode link = JSON.readTree("{\"type\":\"openLink\",\"uri\":\"mmc:jellyfin\"}");
                MAC.pushRaw("{\"type\":\"play\",\"id\":12,\"source\":\"jellyfin\",\"item\":\"" + EPISODE
                        + "\",\"from\":\"resume\"}");
                assertThat(MAC.nextCommand()).isEqualTo(link);
                MAC.pushRaw("{\"type\":\"preview\",\"id\":13,\"source\":\"jellyfin\",\"item\":\"" + EPISODE + "\"}");
                List<JsonNode> upToTheAnswer = upTo("previewResult");
                assertThat(upToTheAnswer.getLast().path("id").asInt()).isEqualTo(13);
                assertThat(upToTheAnswer).noneMatch(message -> "playResult".equals(message.path("type").asString("")));

                // 5. Jellyfin opens on the Mac: Jellyfin lists the app's session, and the Mac reports it in front.
                jellyfin.respondJson("GET", "/Sessions", 200, theAppsSession());
                MAC.pushRaw("{\"type\":\"state\",\"currentApp\":\"jellyfin\",\"power\":\"on\"}");

                // 6. The play is answered ok with the session route, having sent PlayNow to the app's session once,
                // from the episode's resume position. Home Control may take up to 14 s over it, longer than the fake's
                // own wait.
                JsonNode played = await().atMost(Duration.ofSeconds(20))
                        .until(() -> MAC.nextFeedOrAnswer("playResult"), Objects::nonNull);
                assertThat(played.path("id").asInt()).isEqualTo(12);
                assertThat(played.path("ok").asBoolean()).as("the play's answer %s", played).isTrue();
                assertThat(played.path("route").asString()).isEqualTo("jellyfin-session");
                List<FakeJellyfinServer.Recorded> playNow = jellyfin.requests("POST", "/Sessions/" + MAC_SESSION
                        + "/Playing");
                assertThat(playNow).hasSize(1);
                assertThat(playNow.getFirst().query()).containsEntry("playCommand", "PlayNow")
                        .containsEntry("itemIds", EPISODE)
                        .containsEntry("startPositionTicks", String.valueOf(episodeResumeTicks()));

                // Nothing is left for the other journeys. Had the Mac's state been slow to register, the link would
                // have gone again, written before the playResult; a key sent now comes after any such link, and only
                // that link may come before it. The login password is set, so the key goes with the browser's session.
                assertThat(browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/devices/" + id
                                        + "/key/DPAD_UP"))
                                .POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(204);
                assertThat(commandsBefore(fixture("key.json"))).isSubsetOf(List.of(link));
            } finally {
                cleanUp(browser, id);
            }
        }
    }
}
