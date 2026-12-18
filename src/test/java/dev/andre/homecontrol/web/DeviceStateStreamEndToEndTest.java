package dev.andre.homecontrol.web;

import dev.andre.homecontrol.adapters.androidtv.AndroidTvSettings;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.adapters.androidtv.CertificateStore;
import dev.andre.homecontrol.adapters.androidtv.protocol.FakeRemoteServer;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.testsupport.EventStreamReader;
import dev.andre.homecontrol.testsupport.FullAppTest;
import dev.andre.homecontrol.testsupport.TestCredentials;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Spec §9's named end-to-end case: an inbound volume message from the device propagating
 * all the way out as an SSE event. Wires the fake device server, a real {@code AndroidTvSession},
 * the Spring event publisher, the broadcaster's own fan-out thread and a real HTTP client on
 * {@code /events} — the one path where the protocol layer's threading meets the web layer's.
 */
class DeviceStateStreamEndToEndTest extends FullAppTest {

    @LocalServerPort
    int port;

    @Autowired
    DeviceQueries devices;

    @Autowired
    DeviceEnrollment enrollment;

    @Autowired
    CertificateStore certificates;

    @Test
    void streamsAnInboundVolumeMessageOutAsAnSseEvent() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        EventStreamReader events = null;
        try (FakeRemoteServer fakeA = new FakeRemoteServer(); FakeRemoteServer fakeB = new FakeRemoteServer()) {
            certificates.save("shield-a", TestCredentials.clientCertificate());
            certificates.save("shield-b", TestCredentials.clientCertificate());
            enrollment.adopt(AndroidTvSettings.device("shield-a", "Shield A", "127.0.0.1", fakeA.port(),
                    null, Instant.now()));
            enrollment.adopt(AndroidTvSettings.device("shield-b", "Shield B", "127.0.0.1", fakeB.port(),
                    null, Instant.now()));
            await().until(() -> devices.state("shield-a").status() == DeviceStatus.CONNECTED);
            await().until(() -> devices.state("shield-b").status() == DeviceStatus.CONNECTED);

            HttpResponse<Stream<String>> response = http.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/events"))
                            .header("Accept", "text/event-stream")
                            .timeout(Duration.ofSeconds(10))
                            .build(),
                    HttpResponse.BodyHandlers.ofLines());
            assertThat(response.statusCode()).isEqualTo(200);
            events = new EventStreamReader(response);
            List<String> lines = events.lines();

            // Each device's snapshot must show up somewhere in the stream, but not necessarily
            // as the very first lines: a broadcast from either fake device's own connect can
            // race the subscription's snapshot loop and land in between, so asserting on a
            // fixed line position would be flaky.
            await().until(() -> lines.stream().anyMatch(line -> line.contains("\"deviceId\":\"shield-a\"")));
            await().until(() -> lines.stream().anyMatch(line -> line.contains("\"deviceId\":\"shield-b\"")));

            fakeB.pushVolume(12, 100, true);

            await().until(() -> lines.stream().anyMatch(line ->
                    line.contains("\"deviceId\":\"shield-b\"") && line.contains("\"volumeLevel\":12")
                            && line.contains("\"muted\":true")));
            assertThat(lines).contains("event:state");
        } finally {
            // shutdownNow, not close: an SSE stream never ends by itself, and close() would
            // block waiting for this one to.
            http.shutdownNow();
            if (events != null) {
                events.awaitEnd(Duration.ofSeconds(5));
            }
            enrollment.forget("shield-a");
            enrollment.forget("shield-b");
        }
    }
}
