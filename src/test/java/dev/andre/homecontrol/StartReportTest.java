package dev.andre.homecontrol;

import dev.andre.homecontrol.discovery.ssdp.SsdpDiscovery;
import dev.andre.homecontrol.discovery.ssdp.SsdpProperties;
import dev.andre.homecontrol.storage.DataDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/** The start log's one line about what runs where, which a bug report needs first. */
@ExtendWith(OutputCaptureExtension.class)
class StartReportTest {

    @TempDir
    Path data;

    private String describe(Path directory) {
        MockEnvironment environment = new MockEnvironment().withProperty("home-control.cast.enabled", "no")
                .withProperty("home-control.sports.enabled", "off");
        try (SsdpDiscovery ssdp = new SsdpDiscovery(new SsdpProperties(false, "127.0.0.1", 9, 0,
                Duration.ofSeconds(60), 1))) {
            return new StartReport(environment, new DataDirectory(directory), ssdp).describe();
        }
    }

    @Test
    void theLineNamesWhatTheAppRunsOnWhereItsDataIsAndWhatIsOn() {
        assertThat(describe(data))
                .startsWith("Home Control (development build) on Java " + Runtime.version() + ": heap up to "
                        + Runtime.getRuntime().maxMemory() / (1024 * 1024) + " MiB, CPUs: "
                        + Runtime.getRuntime().availableProcessors() + ", time zone " + ZoneId.systemDefault()
                        + ", data in " + data + " (")
                .containsPattern(" \\([0-9]{1,9}\\.[0-9] GiB free\\), SSDP off, ")
                .endsWith(", modules on: androidtv, webos, tizen, upnp, sonos, jellyfin, youtube, tmdb, pinned, workflows");
    }

    @Test
    void aDirectoryWhoseDiskCannotBeAskedIsStillNamed() {
        Path missing = data.resolve("missing");

        assertThat(describe(missing)).contains(", data in " + missing + " (free space unknown), ");
    }

    @Test
    void aStartLogsItOnceWithTheSocketsDiscoveryOpened(CapturedOutput output) {
        try (var app = new SpringApplicationBuilder(HomeControlApplication.class).run("--server.port=0",
                "--home-control.data-dir=" + data, "--home-control.ssdp.enabled=true",
                "--home-control.ssdp.multicast-address=127.0.0.1", "--home-control.ssdp.port=9",
                "--home-control.ssdp.listen-port=0")) {
            int listenPort = app.getBean(SsdpDiscovery.class).listenPort();

            assertThat(output.getOut().lines().filter(line -> line.contains("Home Control ("))).singleElement().asString()
                    .contains(" INFO ")
                    .contains(", data in " + data + " (")
                    .contains(", SSDP searching from port ")
                    .contains(" and listening on port " + listenPort + ", modules on: androidtv, cast, ");
        }
    }
}
