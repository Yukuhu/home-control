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
import java.util.Map;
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

    // One journey (pair, control, unpair, pair again, forget); each step needs the state the previous one left behind.
    @SuppressWarnings("java:S5961")
    @Test
    void pairsControlsAndRepairsAMac() throws Exception {
        // 1. The module is on: the setup page offers the Mac for pairing by address.
        assertThat(get("/setup").body()).contains("<option value=\"mac\">Mac Media Center</option>");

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

        // 10. Forgetting removes the device and its client key.
        HttpResponse<String> forgotten = post("/setup/forget", "id=" + encode(id));
        assertThat(forgotten.statusCode()).isBetween(300, 399);
        assertThat(registry.findById(id)).isEmpty();
        assertThat(devices.states()).doesNotContainKey(id);
        assertThat(deviceSecrets.deviceSecret(secret)).isEmpty();
    }

    /**
     * A Mac signs in to Jellyfin and plays a tile: Home Control tells it the server, approves its Quick Connect code,
     * links its Jellyfin app when it announces it, and a play of a Jellyfin tile reaches Jellyfin as PlayNow for that
     * app's session. The fake session's address and name are not the Mac's, so only the link can have matched it.
     */
    // One journey (pair, connect Jellyfin, sign in, announce, play); each step needs the state the previous one left behind.
    @SuppressWarnings("java:S5961")
    @Test
    void aMacSignsInToJellyfinAndPlaysATile() throws Exception {
        String episode = "3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b";
        String macApp = "e1d2c3b4a5968778695a4b3c2d1e0f9a";
        String macSession = "5a6b7c8d9e0f4a1b8c2d3e4f5a6b7c8d";
        String loginPassword = "household password";
        // Home Control tells devices no loopback address, so the fake server, which listens on 127.0.0.1, is given
        // another one for them. Home Control itself never dials it.
        String addressForDevices = "http://jellyfin.test.example:8096";
        HttpClient browser = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        AtomicBoolean tileSent = new AtomicBoolean();
        String id = null;
        try (FakeJellyfinServer jellyfin = new FakeJellyfinServer().withConnectableServer()
                .respond("GET", "/UserItems/Resume", 200, "resume.json")
                .respond("GET", "/Sessions", 200, "sessions.json")
                .respondJson("POST", "/QuickConnect/Authorize", 200, "true")
                .respondJson("POST", "/Sessions/" + macSession + "/Playing", 204, null)) {
            try {
                // The Mac is paired and connected; connecting Jellyfin then tells it the server. Connecting sets the
                // login password, so pairing comes first.
                id = pairedId(post("/setup/prompt-pair", PAIR_FORM));
                awaitStatus(id, DeviceStatus.CONNECTED);
                String connectForm = "serverUrl=" + encode(jellyfin.url().toString())
                        + "&deviceServerUrl=" + encode(addressForDevices) + "&mode=password&userName=andre"
                        + "&password=" + encode("user password") + "&loginPassword=" + encode(loginPassword)
                        + "&loginPasswordConfirmation=" + encode(loginPassword);
                assertThat(browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                                + "/setup/sources/jellyfin"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(connectForm)).build(),
                        HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(302);

                // 1. The Mac listed jellyfin.v1 and is told the server, by the address devices use.
                assertThat(MAC.lastHelloFeatures()).contains("jellyfin.v1");
                JsonNode server = nextOf("jellyfin", tileSent, episode);
                assertThat(server).isNotNull();
                assertThat(server.path("serverUrl").asString()).isEqualTo(addressForDevices);
                assertThat(server.path("serverId").asString()).isEqualTo(FakeJellyfinServer.SERVER_ID);
                assertThat(server.path("userId").asString()).isEqualTo(FakeJellyfinServer.USER_ID);

                // 2. The Mac's Quick Connect code is approved for Home Control's Jellyfin user.
                MAC.pushRaw("{\"type\":\"jellyfinQuickConnect\",\"id\":3,\"code\":\"482913\"}");
                JsonNode approved = nextOf("jellyfinQuickConnectResult", tileSent, episode);
                assertThat(approved).isNotNull();
                assertThat(approved.path("id").asInt()).isEqualTo(3);
                assertThat(approved.path("ok").asBoolean()).isTrue();
                assertThat(jellyfin.last("POST", "/QuickConnect/Authorize").query())
                        .containsEntry("code", "482913").containsEntry("userId", FakeJellyfinServer.USER_ID);

                // 3. The Mac's Jellyfin app announces itself and is linked to the Mac.
                MAC.pushRaw("{\"type\":\"jellyfinClient\",\"deviceId\":\"" + macApp + "\",\"userId\":\""
                        + FakeJellyfinServer.USER_ID + "\"}");
                String linkedId = id;
                await().atMost(Duration.ofSeconds(10)).until(() -> macApp.equals(jellyfinSetup.settings()
                        .map(JellyfinSettings::sessionLinks).map(links -> links.get(linkedId)).orElse(null)));

                // 4. The app's session is open at an address and under a name that are not the Mac's. The tile is one of
                // the rows the Mac was sent; it is playable here and played through the session.
                jellyfin.respondJson("GET", "/Sessions", 200, """
                        [{"Id":"%s","UserId":"%s","UserName":"andre","Client":"Jellyfin Web","DeviceName":"Safari",
                          "DeviceId":"%s","RemoteEndPoint":"10.9.9.9","IsActive":true,"SupportsMediaControl":true,
                          "SupportsRemoteControl":true,"LastActivityDate":"2026-12-13T09:00:00.0000000Z",
                          "ServerId":"%s"}]""".formatted(macSession, FakeJellyfinServer.USER_ID, macApp,
                        FakeJellyfinServer.SERVER_ID));
                // The rows of a newly connected source are listed when the dashboard first asks for them, as it does.
                browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/rails/jellyfin/resume"))
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
                while (!tileSent.get()) {
                    JsonNode message = MAC.nextFeedOrAnswer();
                    assertThat(message).as("the Mac was sent the tile's row").isNotNull();
                    noteRows(message, tileSent, episode);
                }
                MAC.pushRaw("{\"type\":\"preview\",\"id\":5,\"source\":\"jellyfin\",\"item\":\"" + episode + "\"}");
                JsonNode preview = nextOf("previewResult", tileSent, episode);
                assertThat(preview).isNotNull();
                assertThat(preview.path("id").asInt()).isEqualTo(5);
                assertThat(preview.path("playable").asString()).isEqualTo("yes");
                assertThat(preview.path("route").asString()).isEqualTo("jellyfin-session");

                MAC.pushRaw("{\"type\":\"play\",\"id\":6,\"source\":\"jellyfin\",\"item\":\"" + episode + "\"}");
                JsonNode played = nextOf("playResult", tileSent, episode);
                assertThat(played).isNotNull();
                assertThat(played.path("id").asInt()).isEqualTo(6);
                assertThat(played.path("ok").asBoolean()).isTrue();
                assertThat(played.path("route").asString()).isEqualTo("jellyfin-session");
                assertThat(jellyfin.last("POST", "/Sessions/" + macSession + "/Playing").query())
                        .containsEntry("playCommand", "PlayNow").containsEntry("itemIds", episode);
            } finally {
                // Leave the application as the other journey expects it: no Mac, no Jellyfin, no login password.
                if (id != null) {
                    browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/setup/forget"))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofString("id=" + encode(id))).build(),
                            HttpResponse.BodyHandlers.ofString());
                }
                browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                                + "/setup/sources/jellyfin/disconnect"))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/setup/password/remove"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("current=" + encode(loginPassword))).build(),
                        HttpResponse.BodyHandlers.ofString());
            }
        }
    }
}
