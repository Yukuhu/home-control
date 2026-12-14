package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.FakeMacServer;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.content.FeedRail;
import dev.andre.homecontrol.core.content.FeedSnapshot;
import dev.andre.homecontrol.core.content.FeedTile;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.DevicePlayback;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.testsupport.Fixtures;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A session to a fake Mac that lists {@code feed.v1} and {@code requests.v1}, with Home Control's rows (ADR 0010). */
class MacSessionFeedTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String KEY_REF = "0123456789abcdef";
    private static final MacTimings TIMINGS = new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofSeconds(30));
    /** A liveness ping every 200 ms, for the test that drops the connection (see MacSessionTest). */
    private static final MacTimings LIVENESS = new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofMillis(200));

    private static final String EPISODE = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
    private static final String MATCH = "match-2026-12-10-1930";

    @TempDir
    Path dir;

    private FakeMacServer mac;
    private DeviceRegistry registry;
    private MacSession session;
    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();
    private final FakeHomeFeed feed = new FakeHomeFeed();
    private final FakeDevicePlayback playback = new FakeDevicePlayback();

    @BeforeEach
    void startMac() throws IOException {
        mac = new FakeMacServer();
        registry = new JsonFileDeviceRegistry(dir.resolve("devices.json"));
        feed.show(rows());
        playback.playable.put(MATCH, DevicePlayback.Playable.START_PAGE);
    }

    @AfterEach
    void closeEverything() {
        if (session != null) {
            session.close();
        }
        mac.close();
    }

    /** The rows of {@code feed-snapshot.json}, as Home Control has them. */
    private static FeedSnapshot rows() {
        ContentItem episode = new ContentItem(EPISODE, "jellyfin", ContentKind.EPISODE, "The Long Way Home",
                "S2 E4 · Harbour Lights", URI.create("/sources/jellyfin/images/" + EPISODE + "/Primary"), List.of(),
                0.62);
        ContentItem match = new ContentItem(MATCH, "sport", ContentKind.LIVE_EVENT, "Home Team – Away Team",
                "League match", null, List.of(), null, Instant.parse("2026-12-10T19:30:00Z"),
                Instant.parse("2026-12-10T21:30:00Z"));
        String jellyfin = "http://jf.local:8096/Items/" + EPISODE + "/Images/";
        return new FeedSnapshot(7, List.of(
                new FeedRail("jellyfin", "resume", "Continue watching", FeedRail.Status.READY, null,
                        List.of(new FeedTile(episode, "Jellyfin", URI.create(jellyfin + "Primary"),
                                URI.create(jellyfin + "Backdrop")))),
                new FeedRail("live", "today", "Live today", FeedRail.Status.READY, null,
                        List.of(new FeedTile(match, "Sport", URI.create("https://images.example.org/match-1930.jpg"),
                                null))),
                new FeedRail("youtube", "new", "New on YouTube", FeedRail.Status.LOADING, null, List.of())));
    }

    private void started(HomeFeed rows, DevicePlayback plays, MacTimings timings) {
        Device device = new Device("mac", "Living Room Mac", DeviceKind.MAC, "127.0.0.1",
                Map.of("mac", Map.of(MacSettings.KEY_REF, KEY_REF, "certificateFingerprint", mac.fingerprint())),
                Instant.now());
        secrets.putDeviceSecret(MacSettings.secretName(KEY_REF), FakeMacServer.CLIENT_KEY);
        registry.save(device);
        MacProperties properties = new MacProperties(true, mac.port(), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(30));
        session = new MacSession(device, properties, timings, "0.42.0", registry, secrets,
                new MacContent(() -> rows, () -> plays, () -> null), state -> { }, () -> { });
        session.start();
        await().atMost(Duration.ofSeconds(5)).until(() -> session.state().status() == DeviceStatus.CONNECTED);
    }

    private void started() {
        started(feed, playback, TIMINGS);
    }

    private static JsonNode fixture(String name) throws IOException {
        return JSON.readTree(Fixtures.read("mac/v1/" + name));
    }

    /** The fixture's rows name no source; Home Control's always do. */
    private static JsonNode withoutSources(JsonNode rails) {
        rails.forEach(rail -> ((ObjectNode) rail).remove("source"));
        return rails;
    }

    private void request(String raw) {
        mac.pushRaw(raw);
    }

    private static String play(long id, String from) {
        return """
                {"type":"play","id":%d,"source":"jellyfin","item":"%s","from":"%s"}""".formatted(id, EPISODE, from);
    }

    @Test
    void helloListsTheRowsAndTheRequestsHomeControlHas() {
        started();

        assertThat(mac.lastHelloFeatures()).containsExactly("control.v1", "feed.v1", "requests.v1");
    }

    @Test
    void withoutPlaybackItListsOnlyTheRows() throws InterruptedException {
        started(feed, null, TIMINGS);

        assertThat(mac.lastHelloFeatures()).containsExactly("control.v1", "feed.v1");
        assertThat(mac.nextFeedOrAnswer().path("type").asString()).isEqualTo("feed.snapshot");
    }

    @Test
    void withoutRowsItListsOnlyControl() {
        started(null, playback, TIMINGS);

        assertThat(mac.lastHelloFeatures()).containsExactly("control.v1");
        assertThat(feed.subscribers()).isZero();
    }

    @Test
    void aMacWithoutTheFeedGetsNoRows() {
        mac.welcomeWith("""
                {"type":"welcome","protocol":1,"mmc":{"version":"0.1.0","name":"M"},"features":["control.v1"]}""");
        started();

        // The rows subscribe before the session reports CONNECTED: none was made.
        assertThat(feed.subscribers()).isZero();
    }

    @Test
    void theRowsGoToTheMacAtOnceAsTheProtocolSpellsThem() throws Exception {
        started();

        JsonNode sent = mac.nextFeedOrAnswer();
        JsonNode jellyfinRow = sent.path("rails").get(0).deepCopy();

        JsonNode expected = fixture("feed-snapshot.json");
        assertThat(jellyfinRow).isEqualTo(expected.path("rails").get(0));
        withoutSources(sent.path("rails"));
        withoutSources(expected.path("rails"));
        assertThat(sent).isEqualTo(expected);
        assertThat(feed.subscribers()).isOne();
    }

    @Test
    void aChangedRowFollowsAloneAndAnUnchangedOneNotAtAll() throws Exception {
        started();
        mac.nextFeedOrAnswer("feed.snapshot");
        FeedRail loading = feed.snapshot().rails().get(2);

        feed.tell(new HomeFeed.Change.Rail(7, loading));
        feed.tell(new HomeFeed.Change.Rail(7, new FeedRail("youtube", "new", "New on YouTube",
                FeedRail.Status.FAILED, "YouTube did not answer.", List.of())));

        JsonNode sent = mac.nextFeedOrAnswer();
        ((ObjectNode) sent.path("rail")).remove("source");
        assertThat(sent).isEqualTo(fixture("feed-rail.json"));
    }

    @Test
    void aRowOfAnotherSnapshotOrANewListOfRowsSendsEveryRowAgain() throws Exception {
        started();
        mac.nextFeedOrAnswer("feed.snapshot");

        feed.tell(new HomeFeed.Change.Rail(6, feed.snapshot().rails().getFirst()));
        assertThat(mac.nextFeedOrAnswer().path("type").asString()).isEqualTo("feed.snapshot");

        List<FeedRail> fewer = new ArrayList<>(feed.snapshot().rails());
        fewer.removeLast();
        feed.show(new FeedSnapshot(8, fewer));
        feed.tell(new HomeFeed.Change.Rails(8));

        JsonNode sent = mac.nextFeedOrAnswer();
        assertThat(sent.path("type").asString()).isEqualTo("feed.snapshot");
        assertThat(sent.path("version").asLong()).isEqualTo(8);
        assertThat(sent.path("rails")).hasSize(2);
    }

    @Test
    void playsATileOnThisMacOnlyAndSaysHow() throws Exception {
        started();

        request(Fixtures.read("mac/v1/play.json"));

        assertThat(mac.nextFeedOrAnswer("playResult")).isEqualTo(fixture("play-result-ok.json"));
        assertThat(playback.played).containsExactly("mac " + EPISODE);
    }

    @Test
    void playsFromTheStartWhenAsked() throws Exception {
        started();

        request(play(9, "start"));

        assertThat(mac.nextFeedOrAnswer("playResult").path("ok").asBoolean()).isTrue();
        assertThat(playback.played).containsExactly("mac " + EPISODE + " from start");
    }

    @Test
    void aFailedPlaySaysWhyWithItsCode() throws Exception {
        playback.outcome = new DevicePlayback.Outcome.Failed(DevicePlayback.Failure.NOT_PLAYABLE_HERE,
                "This Mac can't play this stream.");
        started();

        request(Fixtures.read("mac/v1/play.json"));

        assertThat(mac.nextFeedOrAnswer("playResult")).isEqualTo(fixture("play-result-failed.json"));
    }

    @Test
    void aTileHomeControlNoLongerHasIsNotFoundAndNothingPlays() throws Exception {
        started();
        feed.show(new FeedSnapshot(7, List.of()));

        request(Fixtures.read("mac/v1/play.json"));

        JsonNode answer = mac.nextFeedOrAnswer("playResult");
        assertThat(answer.path("ok").asBoolean()).isFalse();
        assertThat(answer.path("reasonCode").asString()).isEqualTo("notFound");
        assertThat(playback.played).isEmpty();
    }

    @Test
    void previewsATileWithoutPlayingIt() throws Exception {
        started();

        request(Fixtures.read("mac/v1/preview.json"));

        assertThat(mac.nextFeedOrAnswer("previewResult")).isEqualTo(fixture("preview-result.json"));
        assertThat(playback.played).isEmpty();
    }

    @Test
    void withoutJellyfinANoStaysNoWithItsReason() throws Exception {
        playback.preview = new DevicePlayback.Preview(DevicePlayback.Playable.NO, null, null,
                "no Jellyfin app is open on Living Room Mac");
        started();

        request(Fixtures.read("mac/v1/preview.json"));

        JsonNode answer = mac.nextFeedOrAnswer("previewResult");
        assertThat(answer.path("playable").asString()).isEqualTo("no");
        assertThat(answer.path("label").asString()).isEqualTo("no Jellyfin app is open on Living Room Mac");
    }

    @Test
    void aStartPageIsPlayableWithItsOwnRoute() throws Exception {
        playback.preview = new DevicePlayback.Preview(DevicePlayback.Playable.START_PAGE, "app-link",
                "Opens Netflix on the Mac", null);
        started();

        request(Fixtures.read("mac/v1/preview.json"));

        JsonNode answer = mac.nextFeedOrAnswer("previewResult");
        assertThat(answer.path("playable").asString()).isEqualTo("yes");
        assertThat(answer.path("route").asString()).isEqualTo("start-page");
        assertThat(answer.path("label").asString()).isEqualTo("Opens Netflix on the Mac");
    }

    @Test
    void refreshesARowByItsKey() throws Exception {
        started();

        request(Fixtures.read("mac/v1/refresh.json"));

        assertThat(mac.nextFeedOrAnswer("refreshResult")).isEqualTo(fixture("refresh-result-ok.json"));
        assertThat(feed.refreshed).containsExactly("jellyfin/resume");
    }

    @Test
    void aRowHomeControlDoesNotHaveIsNotFound() throws Exception {
        started();

        request("""
                {"type":"refresh","id":6,"source":"jellyfin","rail":"jellyfin.later"}""");

        JsonNode answer = mac.nextFeedOrAnswer("refreshResult");
        assertThat(answer.path("ok").asBoolean()).isFalse();
        assertThat(answer.path("reasonCode").asString()).isEqualTo("notFound");
        assertThat(feed.refreshed).isEmpty();
    }

    @Test
    void aThirdPlayAtOnceIsRefusedAtOnceAndTheOthersStillPlay() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        playback.hold = release;
        started();

        request(play(11, "resume"));
        request(play(12, "resume"));
        await().atMost(Duration.ofSeconds(5)).until(() -> playback.played.size() == 2);
        request(play(13, "resume"));

        JsonNode refused = mac.nextFeedOrAnswer("playResult");
        assertThat(refused.path("id").asLong()).isEqualTo(13);
        assertThat(refused.path("ok").asBoolean()).isFalse();
        assertThat(refused.path("reason").asString()).isEqualTo(MacRequests.TOO_MANY);

        release.countDown();
        List<Long> played = List.of(mac.nextFeedOrAnswer("playResult").path("id").asLong(),
                mac.nextFeedOrAnswer("playResult").path("id").asLong());
        assertThat(played).containsExactlyInAnyOrder(11L, 12L);
        assertThat(playback.played).hasSize(2);
    }

    @Test
    void atMostTenPlaysAMinute() throws Exception {
        started();

        for (int id = 1; id <= MacRequests.MAX_PLAYS_A_MINUTE; id++) {
            request(play(id, "resume"));
            assertThat(mac.nextFeedOrAnswer("playResult").path("ok").asBoolean()).isTrue();
        }
        request(play(99, "resume"));

        JsonNode refused = mac.nextFeedOrAnswer("playResult");
        assertThat(refused.path("ok").asBoolean()).isFalse();
        assertThat(refused.path("reason").asString()).isEqualTo(MacRequests.TOO_MANY);
        assertThat(playback.played).hasSize(MacRequests.MAX_PLAYS_A_MINUTE);
    }

    @Test
    void aNewConnectionGetsEveryRowAgainAndTheOldOneStopsListening() throws Exception {
        started(feed, playback, LIVENESS);
        mac.nextFeedOrAnswer("feed.snapshot");

        mac.dropConnections();

        await().atMost(Duration.ofSeconds(5)).until(() -> mac.hellos() == 2);
        assertThat(mac.nextFeedOrAnswer("feed.snapshot")).isNotNull();
        assertThat(feed.subscribers()).isOne();
    }

    @Test
    void closingTheSessionStopsListeningToTheRows() throws Exception {
        started();
        mac.nextFeedOrAnswer("feed.snapshot");

        session.close();

        assertThat(feed.subscribers()).isZero();
    }
}
