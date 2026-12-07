package dev.andre.homecontrol.web;

import dev.andre.homecontrol.adapters.mac.protocol.FakeMacServer;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.DeviceStatus;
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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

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
}
