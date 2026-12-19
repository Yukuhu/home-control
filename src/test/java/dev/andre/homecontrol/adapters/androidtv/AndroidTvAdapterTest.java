package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.adapters.androidtv.protocol.FakeRemoteServer;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.RemoteKey;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import dev.andre.homecontrol.discovery.MdnsBrowser;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.TestCredentials;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class AndroidTvAdapterTest {

    @TempDir
    Path dir;

    private AndroidTvProperties properties() {
        return new AndroidTvProperties(true, "shield", Duration.ofSeconds(10), Duration.ofSeconds(1), Duration.ofSeconds(4));
    }

    @Test
    void validateRejectsAPortOutOfRange() {
        Device device = new Device("x", "X", DeviceKind.ANDROID_TV, "10.0.0.9",
                java.util.Map.of("androidtv", java.util.Map.of("port", "70000")), Instant.now());
        AndroidTvAdapter adapter = adapter(new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "pw".toCharArray()));

        assertThatThrownBy(() -> adapter.validate(device))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("androidtv port must be an integer between 1 and 65535");
    }

    private AndroidTvAdapter adapter(CertificateStore certificates) {
        return new AndroidTvAdapter(certificates, properties(), new MdnsDiscovery(false), event -> { });
    }

    @Test
    void reportsTheForegroundAppLive() {
        Device device = AndroidTvSettings.device("shield", "Shield", "127.0.0.1", 6466, null, Instant.now());

        assertThat(adapter(new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray()))
                .foregroundAppReporting(device))
                .isEqualTo(dev.andre.homecontrol.core.ForegroundAppReporting.LIVE);
    }

    @Test
    void declaresRemoteKeysAppLinksAndAndroidApps() {
        Device device = AndroidTvSettings.device("shield", "Shield", "127.0.0.1", 6466, null, Instant.now());

        assertThat(adapter(new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray()))
                .capabilities(device))
                .containsExactlyInAnyOrder(Capability.REMOTE_KEYS, Capability.APP_LINK, Capability.ANDROID_APPS);
    }

    @Test
    void withoutACredentialTheHandleIsUnpairedAndNoCredentialIsCreated() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer()) {
            CertificateStore certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
            Device device = AndroidTvSettings.device("shield", "Shield", "127.0.0.1", remote.port(), null, Instant.now());
            List<DeviceState> seen = new CopyOnWriteArrayList<>();

            try (DeviceHandle handle = adapter(certificates).connect(device, seen::add)) {
                assertThat(handle.state().status()).isEqualTo(DeviceStatus.UNPAIRED);
                var homeKey = new Action.PressKey(RemoteKey.HOME);
                assertThatThrownBy(() -> handle.execute(homeKey))
                        .isInstanceOf(DeviceOfflineException.class)
                        .hasMessageContaining("paired");
            }
            assertThat(seen).extracting(DeviceState::status).containsExactly(DeviceStatus.UNPAIRED);
            assertThat(remote.connections()).isZero();
            assertThat(Files.exists(dir.resolve(DataDirectory.KEYSTORE))).isFalse();
        }
    }

    @Test
    void executesAKeyPressOnceConnected() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer()) {
            CertificateStore certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
            certificates.save("shield", TestCredentials.clientCertificate());
            Device device = AndroidTvSettings.device("shield", "Shield", "127.0.0.1", remote.port(), null, Instant.now());

            try (DeviceHandle handle = adapter(certificates).connect(device, state -> { })) {
                await().until(() -> handle.state().status() == DeviceStatus.CONNECTED);

                handle.execute(new Action.PressKey(RemoteKey.DPAD_UP));

                assertThat(remote.nextKeyPress()).isEqualTo(19);
            }
        }
    }

    @Test
    void aDeviceThatAnnouncesItselfIsReconnectedAtOnce() throws Exception {
        assertReconnectedAtOnceWhenAnnouncedAt(List.of(InetAddress.ofLiteral("127.0.0.1")));
    }

    /** The device is matched by the address it was added with, the IPv4 one, wherever the service lists it. */
    @Test
    void anAnnouncementThatListsIpv6FirstStillReconnects() throws Exception {
        assertReconnectedAtOnceWhenAnnouncedAt(
                List.of(InetAddress.ofLiteral("fe80::1"), InetAddress.ofLiteral("127.0.0.1")));
    }

    private void assertReconnectedAtOnceWhenAnnouncedAt(List<InetAddress> announced) throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer()) {
            CertificateStore certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
            certificates.save("shield", TestCredentials.clientCertificate());
            Device device = AndroidTvSettings.device("shield", "Shield", "127.0.0.1", remote.port(), null, Instant.now());
            MdnsDiscovery discovery = new MdnsDiscovery(false);
            // Retries a minute apart: only the announcement can bring the device back within the test.
            AndroidTvAdapter adapter = new AndroidTvAdapter(certificates,
                    new AndroidTvProperties(true, "shield", Duration.ofSeconds(10), Duration.ofMinutes(1),
                            Duration.ofMinutes(1)), discovery, event -> { });

            try (DeviceHandle handle = adapter.connect(device, state -> { })) {
                await().until(() -> handle.state().status() == DeviceStatus.CONNECTED);
                remote.hangUp();
                await().until(() -> handle.state().status() == DeviceStatus.DISCONNECTED);

                discovery.resolved(new MdnsBrowser.MdnsService(MdnsDiscovery.SERVICE_TYPE, "SHIELD", announced,
                        remote.port(), Map.of()));

                await().atMost(Duration.ofSeconds(10)).until(() -> handle.state().status() == DeviceStatus.CONNECTED);
            }
        }
    }

    @Test
    void opensAnAppLinkOnceConnected() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer()) {
            CertificateStore certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
            certificates.save("shield", TestCredentials.clientCertificate());
            Device device = AndroidTvSettings.device("shield", "Shield", "127.0.0.1", remote.port(), null, Instant.now());

            try (DeviceHandle handle = adapter(certificates).connect(device, state -> { })) {
                await().until(() -> handle.state().status() == DeviceStatus.CONNECTED);

                handle.execute(new Action.OpenAppLink(URI.create("https://www.netflix.com/title/80057281")));

                assertThat(remote.nextAppLink()).isEqualTo("https://www.netflix.com/title/80057281");
            }
        }
    }

    @Test
    void sendsCanonicalServiceLinksVerbatim() throws Exception {
        try (FakeRemoteServer remote = new FakeRemoteServer()) {
            CertificateStore certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
            certificates.save("shield", TestCredentials.clientCertificate());
            Device device = AndroidTvSettings.device("shield", "Shield", "127.0.0.1", remote.port(), null, Instant.now());

            try (DeviceHandle handle = adapter(certificates).connect(device, state -> { })) {
                await().until(() -> handle.state().status() == DeviceStatus.CONNECTED);

                handle.execute(new Action.OpenAppLink(
                        ServiceLinks.primeVideoDetail("amzn1.dv.gti.8eb3c4a1-1b2c-4d5e-9f60-718293a4b5c6")));
                assertThat(remote.nextAppLink())
                        .isEqualTo("https://app.primevideo.com/detail?gti=amzn1.dv.gti.8eb3c4a1-1b2c-4d5e-9f60-718293a4b5c6");

                handle.execute(new Action.OpenAppLink(ServiceLinks.netflixTitle("80057281")));
                assertThat(remote.nextAppLink()).isEqualTo("https://www.netflix.com/title/80057281");
            }
        }
    }

    @Test
    void retainingCredentialsKeepsTheKeysOfRegisteredAndroidTvsOnly() {
        CertificateStore certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
        certificates.save("living", TestCredentials.clientCertificate());
        certificates.save("kitchen", TestCredentials.clientCertificate());
        certificates.save("abandoned", TestCredentials.clientCertificate());
        Device living = AndroidTvSettings.device("living", "Living", "10.0.0.9", 6466, null, Instant.now());
        Device kitchenSpeaker = new Device("kitchen", "Kitchen", DeviceKind.CAST, "10.0.0.10",
                java.util.Map.of("cast", java.util.Map.of("port", "8009")), Instant.now());

        adapter(certificates).retainCredentials(List.of(living, kitchenSpeaker));

        assertThat(certificates.load("living")).isPresent();
        assertThat(certificates.load("kitchen")).isEmpty();
        assertThat(certificates.load("abandoned")).isEmpty();
    }

    @Test
    void anUnreadableKeystoreFailsAtAdapterStart() {
        new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "correct".toCharArray())
                .save("x", TestCredentials.clientCertificate());
        AndroidTvAdapter adapter = adapter(new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "wrong".toCharArray()));

        assertThatThrownBy(adapter::verifyCredentialStore)
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("password")
                .hasMessageContaining(dir.resolve(DataDirectory.KEYSTORE).toString());
    }

    @Test
    void forgetDeletesOnlyThatDevicesCredential() {
        CertificateStore certificates = new CertificateStore(dir.resolve(DataDirectory.KEYSTORE), "shield".toCharArray());
        certificates.save("forgotten", TestCredentials.clientCertificate());
        certificates.save("kept", TestCredentials.clientCertificate());
        Device device = AndroidTvSettings.device("forgotten", "Shield", "127.0.0.1", 6466, null, Instant.now());

        adapter(certificates).forget(device);

        assertThat(certificates.load("forgotten")).isEmpty();
        assertThat(certificates.load("kept")).isPresent();
    }
}
