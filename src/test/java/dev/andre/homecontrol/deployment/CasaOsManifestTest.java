package dev.andre.homecontrol.deployment;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

class CasaOsManifestTest {

    private static final Path DEFAULT = Path.of("casaos/docker-compose.yml");
    private static final Path BLUETOOTH = Path.of("casaos/docker-compose.bluetooth.yml");

    @Test
    void declaresPersistentHostNetworkedShieldRemote() throws Exception {
        Map<String, Object> manifest = manifest(DEFAULT);

        Map<String, Object> service = map(map(manifest, "services"), "shield-remote");
        assertThat(service)
                .containsEntry("image", "ghcr.io/yukuhu/home-control:latest")
                .containsEntry("network_mode", "host")
                .containsEntry("restart", "unless-stopped")
                .doesNotContainKey("ports");
        // CasaOS fills in the host's time zone. The app generates its keystore password, so nothing here sets one.
        assertThat(map(service, "environment")).containsExactly(entry("TZ", "$TZ"));

        List<Map<String, Object>> volumes = maps(service, "volumes");
        assertThat(volumes).singleElement().satisfies(volume -> {
            assertThat(volume)
                    .containsEntry("type", "bind")
                    .containsEntry("source", "/DATA/AppData/$AppID/data")
                    .containsEntry("target", "/data");
        });

        Map<String, Object> serviceMetadata = map(service, "x-casaos");
        assertThat(maps(serviceMetadata, "ports")).singleElement().satisfies(port ->
                assertThat(port).containsEntry("container", "8080"));
        assertThat(maps(serviceMetadata, "volumes")).singleElement().satisfies(volume ->
                assertThat(volume).containsEntry("container", "/data"));

        Map<String, Object> metadata = map(manifest, "x-casaos");
        assertThat(metadata)
                .containsEntry("id", "dev.andre.shield-remote")
                .containsEntry("main", "shield-remote")
                .containsEntry("index", "/")
                .containsEntry("port_map", "8080")
                .containsEntry("scheme", "http")
                .containsEntry("category", "Home")
                .containsEntry("architectures", List.of("amd64", "arm64"));
    }

    /** What the CasaOS app list and its install form say: once it was a remote for one kind of TV, and still said so. */
    @Test
    void theDescriptionsNameTodaysProduct() throws Exception {
        for (Path file : List.of(DEFAULT, BLUETOOTH)) {
            Map<String, Object> manifest = manifest(file);
            Map<String, Object> metadata = map(manifest, "x-casaos");
            assertThat(english(metadata, "tagline")).as("the tagline in %s", file)
                    .contains("TVs", "speakers", "media")
                    .doesNotContain("Shield");
            assertThat(english(metadata, "description")).as("the description in %s", file)
                    .contains("Android TV", "Google Cast", "LG", "Samsung", "Sonos", "Jellyfin", "YouTube");

            Map<String, Object> service = map(map(manifest, "services"), "shield-remote");
            Map<String, Object> form = map(service, "x-casaos");
            assertThat(maps(form, "ports")).as("the ports in %s", file).singleElement().satisfies(port ->
                    assertThat(english(port, "description")).isEqualTo("Home Control web page"));
            assertThat(maps(form, "volumes")).as("the volumes in %s", file)
                    .filteredOn(volume -> "/data".equals(volume.get("container")))
                    .singleElement()
                    .satisfies(volume -> assertThat(english(volume, "description"))
                            .contains("settings", "devices", "keys", "back it up as a whole"));
        }
    }

    /** Someone who installs it from the app list reads this and no guide. */
    @Test
    void theBluetoothDescriptionSaysThatItIsTrustedWithTheHost() throws Exception {
        Map<String, Object> manifest = manifest(BLUETOOTH);

        assertThat(english(map(manifest, "x-casaos"), "description"))
                .contains("Bluetooth speakers", "as root", "trusted with the whole host");
        Map<String, Object> service = map(map(manifest, "services"), "shield-remote");
        assertThat(maps(map(service, "x-casaos"), "volumes"))
                .filteredOn(volume -> "/run/dbus".equals(volume.get("container")))
                .singleElement()
                .satisfies(volume -> assertThat(english(volume, "description"))
                        .as("a read-only mount of the socket's directory takes nothing away from who talks to the bus")
                        .doesNotContain("read-only"));
    }

    private static Map<String, Object> manifest(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            return new Yaml().load(input);
        }
    }

    private static String english(Map<String, Object> parent, String key) {
        return (String) map(parent, key).get("en_US");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Map<String, Object> parent, String key) {
        return (Map<String, Object>) parent.get(key);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Map<String, Object> parent, String key) {
        return (List<Map<String, Object>>) parent.get(key);
    }
}
