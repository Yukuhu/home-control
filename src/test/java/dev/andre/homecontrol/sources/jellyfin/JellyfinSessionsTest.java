package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.testsupport.FakeHttpServer;
import dev.andre.homecontrol.testsupport.Response;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class JellyfinSessionsTest {

    private static final String ITEM_ID = "3f2a1b2c3d4e5f60718293a4b5c6d7e8";

    private final JellyfinClient client = new JellyfinClient(new JellyfinProperties(true, Duration.ofSeconds(2),
            Duration.ofSeconds(5), 20, Duration.ofSeconds(30)));
    private final JellyfinSetupService setup = mock(JellyfinSetupService.class);
    private final JellyfinSessions sessions = new JellyfinSessions(client, setup, JellyfinSessions::resolve);
    private FakeJellyfinServer fake;

    @AfterEach
    void closeFake() {
        if (fake != null) {
            fake.close();
        }
    }

    private void connected(Map<String, String> sessionLinks) throws IOException {
        fake = new FakeJellyfinServer();
        fake.respond("GET", "/Sessions", 200, "sessions.json");
        given(setup.connection()).willReturn(Optional.of(
                new JellyfinConnection(fake.url(), "tok", "hc-test-device", FakeJellyfinServer.USER_ID)));
        given(setup.settings()).willReturn(Optional.of(settingsWithLinks(sessionLinks)));
    }

    private static JellyfinSettings settingsWithLinks(Map<String, String> links) {
        return new JellyfinSettings(URI.create("http://nas:8096"), URI.create("http://nas:8096"),
                "server-1", "nas", "10.11.2", FakeJellyfinServer.USER_ID, "andre",
                JellyfinSettings.AuthMode.PASSWORD, "hc-test-device", "F007D354", links);
    }

    private static Device device(String name, String host) {
        return new Device("dev-" + name, name, DeviceKind.ANDROID_TV, host, Map.of(), Instant.EPOCH);
    }

    private static JellyfinSession session(String id, String deviceId, String name, String address, Instant lastActivity) {
        return new JellyfinSession(id, deviceId, name, "Test client", address, lastActivity, true);
    }

    @Test
    void aDormantOrDisconnectedAppIsNotReadyForPlayback() throws IOException {
        connected(Map.of());
        fake.respondJson("GET", "/Sessions", 200, """
                [
                  {"Id":"old", "DeviceId":"shield", "SupportsMediaControl":true,
                   "IsActive":false, "SupportsRemoteControl":true},
                  {"Id":"disconnected", "DeviceId":"shield", "SupportsMediaControl":true,
                   "IsActive":true, "SupportsRemoteControl":false}
                ]
                """);

        assertThat(sessions.controllable()).isEmpty();
    }

    @Test
    void listsControllableSessionsExceptOurOwn() throws IOException {
        connected(Map.of());

        List<JellyfinSession> controllable = sessions.controllable();

        assertThat(controllable).extracting(JellyfinSession::id)
                .containsExactly("1d2c3b4a59687f6e5d4c3b2a19081726", "2e3d4c5b6a7980f1e2d3c4b5a6978801");
        JellyfinSession first = controllable.getFirst();
        assertThat(first.client()).isEqualTo("Android TV");
        assertThat(first.deviceName()).isEqualTo("SHIELD Android TV");
        assertThat(first.remoteAddress()).isEqualTo("192.168.1.50");
        assertThat(first.lastActivity()).isEqualTo(Instant.parse("2026-09-16T08:30:11.1234567Z"));

        FakeJellyfinServer.Recorded recorded = fake.last("GET", "/Sessions");
        assertThat(recorded.query()).isEqualTo(Map.of("controllableByUserId", FakeJellyfinServer.USER_ID));
        assertThat(recorded.header("authorization")).contains("Token=\"tok\"");
    }

    @Test
    void matchesTheDeviceByAddress() throws IOException {
        connected(Map.of());

        Optional<JellyfinSession> match = sessions.sessionFor(device("Living Room", "192.168.1.50"));

        assertThat(match).isPresent();
        assertThat(match.orElseThrow().id()).isEqualTo("1d2c3b4a59687f6e5d4c3b2a19081726");
    }

    @Test
    void anExplicitLinkWinsAndIsAuthoritative() throws IOException {
        connected(Map.of("dev-Living Room", "TW96aWxsYS81LjAgKFgxMTsgTGludXg"));

        Optional<JellyfinSession> linked = sessions.sessionFor(device("Living Room", "192.168.1.50"));
        assertThat(linked).isPresent();
        assertThat(linked.orElseThrow().id()).isEqualTo("2e3d4c5b6a7980f1e2d3c4b5a6978801");

        fake.close();
        connected(Map.of("dev-Living Room", "gone-device"));
        assertThat(sessions.sessionFor(device("Living Room", "192.168.1.50"))).isEmpty();
    }

    @Test
    void fallsBackToAUniqueDeviceName() throws IOException {
        connected(Map.of());

        Optional<JellyfinSession> byName = sessions.sessionFor(device("firefox", "10.9.9.9"));
        assertThat(byName).isPresent();
        assertThat(byName.orElseThrow().deviceName()).isEqualTo("Firefox");

        Instant now = Instant.parse("2026-09-16T09:00:00Z");
        List<JellyfinSession> twins = List.of(
                session("s1", "d1", "Twin", "10.1.1.1", now),
                session("s2", "d2", "Twin", "10.1.1.2", now));
        assertThat(JellyfinSessions.match("Twin", Set.of("10.0.0.1"), twins, null)).isEmpty();
    }

    @Test
    void aDeviceThatLinksItsSessionCountsNoOtherBeforeItLinksOne() throws IOException {
        connected(Map.of());
        // At the Shield session's address and with the Firefox session's name: either would match it otherwise.
        Device mac = device("Firefox", "192.168.1.50");

        assertThat(sessions.sessionFor(mac)).isPresent();
        int asked = fake.requests("GET", "/Sessions").size();

        assertThat(sessions.linkedSessionFor(mac)).isEmpty();
        assertThat(fake.requests("GET", "/Sessions")).hasSize(asked + 1);
    }

    @Test
    void aDeviceThatLinksItsSessionCountsTheSessionItLinked() throws IOException {
        connected(Map.of("dev-Mac", "TW96aWxsYS81LjAgKFgxMTsgTGludXg"));

        assertThat(sessions.linkedSessionFor(device("Mac", "10.9.9.9"))).map(JellyfinSession::id)
                .contains("2e3d4c5b6a7980f1e2d3c4b5a6978801");

        fake.close();
        connected(Map.of("dev-Mac", "gone-device"));
        assertThat(sessions.linkedSessionFor(device("Mac", "192.168.1.50"))).isEmpty();
    }

    @Test
    void aDeviceThatLinksItsSessionFailsLikeAnyOtherWhenJellyfinRefuses() throws IOException {
        connected(Map.of());
        fake.respondJson("GET", "/Sessions", 401, "{}");
        Device mac = device("Mac", "192.168.1.60");

        assertThatThrownBy(() -> sessions.linkedSessionFor(mac)).isInstanceOf(JellyfinException.class);
    }

    @Test
    void amongSeveralAddressMatchesPrefersTheNameThenTheMostRecent() {
        Instant t0800 = Instant.parse("2026-09-16T08:00:00Z");
        Instant t0900 = Instant.parse("2026-09-16T09:00:00Z");
        Instant t0700 = Instant.parse("2026-09-16T07:00:00Z");
        List<JellyfinSession> atAddress = List.of(
                session("sa", "da", "A", "172.17.0.1", t0800),
                session("sb", "db", "B", "172.17.0.1", t0900),
                session("ss", "ds", "Shield", "172.17.0.1", t0700));

        assertThat(JellyfinSessions.match("Shield", Set.of("172.17.0.1"), atAddress, null))
                .map(JellyfinSession::id).contains("ss");
        assertThat(JellyfinSessions.match("Other", Set.of("172.17.0.1"), atAddress, null))
                .map(JellyfinSession::id).contains("sb");
    }

    @Test
    void normalizesAddresses() {
        assertThat(JellyfinSessions.normalizeAddress("::ffff:192.168.1.50")).isEqualTo("192.168.1.50");
        assertThat(JellyfinSessions.normalizeAddress("192.168.1.50:51234")).isEqualTo("192.168.1.50");
        assertThat(JellyfinSessions.normalizeAddress("[FE80::1%eth0]:8096")).isEqualTo("fe80::1");
        assertThat(JellyfinSessions.normalizeAddress("FE80::1")).isEqualTo("fe80::1");
        assertThat(JellyfinSessions.normalizeAddress(" 10.0.0.2 ")).isEqualTo("10.0.0.2");
    }

    @Test
    void playNowSendsTheDocumentedCommand() throws IOException {
        connected(Map.of());
        fake.respondJson("POST", "/Sessions/1d2c3b4a59687f6e5d4c3b2a19081726/Playing", 204, null);

        sessions.playNow("1d2c3b4a59687f6e5d4c3b2a19081726", ITEM_ID, 6_120_000_000L);

        FakeJellyfinServer.Recorded recorded = fake.last("POST", "/Sessions/1d2c3b4a59687f6e5d4c3b2a19081726/Playing");
        assertThat(recorded.query()).isEqualTo(Map.of(
                "playCommand", "PlayNow", "itemIds", ITEM_ID, "startPositionTicks", "6120000000"));
        assertThat(recorded.body()).isEmpty();

        sessions.playNow("1d2c3b4a59687f6e5d4c3b2a19081726", ITEM_ID, 0);
        FakeJellyfinServer.Recorded second = fake.last("POST", "/Sessions/1d2c3b4a59687f6e5d4c3b2a19081726/Playing");
        // Jellyfin for Android TV goes on where the household stopped when it is told no position.
        assertThat(second.query()).isEqualTo(Map.of(
                "playCommand", "PlayNow", "itemIds", ITEM_ID, "startPositionTicks", "0"));
    }

    @Test
    void aClosedSessionIsNamed() throws IOException {
        connected(Map.of());
        fake.respondJson("POST", "/Sessions/1d2c3b4a59687f6e5d4c3b2a19081726/Playing", 404, "{}");

        assertThatThrownBy(() -> sessions.playNow("1d2c3b4a59687f6e5d4c3b2a19081726", ITEM_ID, 0))
                .isInstanceOf(JellyfinException.class)
                .extracting(e -> ((JellyfinException) e).kind())
                .isEqualTo(ContentSourceException.Kind.NOT_FOUND);
        assertThatThrownBy(() -> sessions.playNow("1d2c3b4a59687f6e5d4c3b2a19081726", ITEM_ID, 0))
                .hasMessage("The Jellyfin app on that device has closed its session");
    }

    @Test
    void sessionIdsAndItemIdsAreValidated() throws IOException {
        connected(Map.of());

        assertThatThrownBy(() -> sessions.playNow("../x", ITEM_ID, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> sessions.playNow(ITEM_ID, "../y", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThat(fake.requests()).isEmpty();
    }

    @Test
    void sessionsWithoutAnIdAndHomeControlsOwnAreNeverOffered() throws IOException {
        connected(Map.of());
        fake.respondJson("GET", "/Sessions", 200, """
                [
                  {"Id":"", "DeviceId":"shield", "SupportsMediaControl":true},
                  {"Id":"own", "DeviceId":"hc-test-device", "SupportsMediaControl":true}
                ]
                """);

        assertThat(sessions.controllable()).isEmpty();
    }

    @Test
    void withoutAConnectionThereAreNoSessionsToAsk() {
        given(setup.settings()).willReturn(Optional.empty());
        given(setup.connection()).willReturn(Optional.empty());
        Device shield = device("Shield", "192.168.1.50");

        assertThatThrownBy(() -> sessions.sessionFor(shield))
                .isInstanceOf(JellyfinException.class).hasMessage("Jellyfin is not connected");
        assertThatThrownBy(() -> sessions.linkedSessionFor(shield))
                .isInstanceOf(JellyfinException.class).hasMessage("Jellyfin is not connected");
        assertThatThrownBy(sessions::controllable)
                .isInstanceOf(JellyfinException.class).hasMessage("Jellyfin is not connected");
    }

    @Test
    void aPlayNowTheServerRefusesForAnotherReasonKeepsItsReason() throws IOException {
        connected(Map.of());
        fake.respondJson("POST", "/Sessions/1d2c3b4a59687f6e5d4c3b2a19081726/Playing", 401, "{}");

        assertThatThrownBy(() -> sessions.playNow("1d2c3b4a59687f6e5d4c3b2a19081726", ITEM_ID, 0))
                .isInstanceOf(JellyfinException.class)
                .hasMessageNotContaining("closed its session")
                .extracting(e -> ((JellyfinException) e).kind())
                .isEqualTo(ContentSourceException.Kind.UNAUTHORIZED);
    }

    @Test
    void aBlankLinkIsNoLinkAndABlankAddressMatchesNothing() {
        Instant now = Instant.parse("2026-09-16T08:00:00Z");
        List<JellyfinSession> found = List.of(
                session("s1", "d1", "Living Room", "192.168.1.50", now),
                session("s2", "d2", "Kitchen", "", now));

        assertThat(JellyfinSessions.match("Shield", Set.of("192.168.1.50"), found, " "))
                .map(JellyfinSession::id).contains("s1");
        assertThat(JellyfinSessions.match("Shield", Set.of(""), found, null)).isEmpty();
    }

    @Test
    void normalizesUnusualAddresses() {
        assertThat(JellyfinSessions.normalizeAddress(null)).isEmpty();
        assertThat(JellyfinSessions.normalizeAddress("[fe80::1")).isEqualTo("fe80::1");
        assertThat(JellyfinSessions.normalizeAddress("::ffff:abcd")).isEqualTo("::ffff:abcd");
    }

    @Test
    void playNowWithinATimeSendsTheSameCommand() throws IOException {
        connected(Map.of());
        String session = "1d2c3b4a59687f6e5d4c3b2a19081726";
        String playing = "/Sessions/" + session + "/Playing";
        fake.respondJson("POST", playing, 204, null);

        for (long ticks : new long[] {6_120_000_000L, 0}) {
            sessions.playNow(session, ITEM_ID, ticks);
            FakeJellyfinServer.Recorded unbounded = fake.last("POST", playing);
            sessions.playNow(session, ITEM_ID, ticks, Duration.ofSeconds(5));
            FakeJellyfinServer.Recorded bounded = fake.last("POST", playing);

            assertThat(bounded.query()).isEqualTo(unbounded.query());
            assertThat(bounded.body()).isEqualTo(unbounded.body()).isEmpty();
            assertThat(bounded.header("authorization")).isEqualTo(unbounded.header("authorization"));
        }
        assertThat(fake.requests("POST", playing)).hasSize(4);
        assertThat(fake.requests("POST", playing).get(1).query()).isEqualTo(Map.of(
                "playCommand", "PlayNow", "itemIds", ITEM_ID, "startPositionTicks", "6120000000"));
        assertThat(fake.last("POST", playing).query()).isEqualTo(Map.of(
                "playCommand", "PlayNow", "itemIds", ITEM_ID, "startPositionTicks", "0"));

        fake.respondJson("POST", playing, 404, "{}");
        Duration within = Duration.ofSeconds(5);
        assertThatThrownBy(() -> sessions.playNow(session, ITEM_ID, 0, within))
                .isInstanceOf(JellyfinException.class)
                .hasMessage("The Jellyfin app on that device has closed its session")
                .extracting(e -> ((JellyfinException) e).kind())
                .isEqualTo(ContentSourceException.Kind.NOT_FOUND);
    }

    @Test
    void playNowWithinATimeGivesUpWhenJellyfinDoesNotAnswer() throws IOException {
        String session = "1d2c3b4a59687f6e5d4c3b2a19081726";
        String playing = "/Sessions/" + session + "/Playing";
        CountDownLatch release = new CountDownLatch(1);
        // Long enough for the request to reach the fake on a stalled runner before the client gives up. The client's
        // own request timeout never comes, so only the time given can end the call.
        Duration within = Duration.ofSeconds(1);
        try (FakeHttpServer silent = FakeHttpServer.start();
             JellyfinClient patient = new JellyfinClient(new JellyfinProperties(true, Duration.ofSeconds(2),
                     Duration.ofMinutes(5), 20, Duration.ofSeconds(30)))) {
            var patientSessions = new JellyfinSessions(patient, setup, JellyfinSessions::resolve);
            silent.hold("POST", playing, release, Response.empty(204));
            given(setup.connection()).willReturn(Optional.of(
                    new JellyfinConnection(silent.url(), "tok", "hc-test-device", FakeJellyfinServer.USER_ID)));
            try {
                assertThatThrownBy(() -> patientSessions.playNow(session, ITEM_ID, 0, within))
                        .isInstanceOf(JellyfinException.class);

                assertThat(silent.count("POST", playing)).isEqualTo(1);
            } finally {
                release.countDown();
            }
        }
    }
}
