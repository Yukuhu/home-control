package dev.andre.homecontrol.adapters.mac;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import dev.andre.homecontrol.adapters.mac.protocol.FakeMacServer;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.content.FeedRail;
import dev.andre.homecontrol.core.content.FeedSnapshot;
import dev.andre.homecontrol.core.content.FeedTile;
import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.content.JellyfinAccess;
import dev.andre.homecontrol.core.content.JellyfinAccess.Approval;
import dev.andre.homecontrol.core.content.JellyfinAccess.Endpoint;
import dev.andre.homecontrol.core.content.JellyfinAccess.Link;
import dev.andre.homecontrol.core.content.JellyfinAccess.Refusal;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.DevicePlayback;
import dev.andre.homecontrol.device.JsonFileDeviceRegistry;
import dev.andre.homecontrol.testsupport.Fixtures;
import dev.andre.homecontrol.testsupport.InMemoryDeviceSecrets;
import dev.andre.homecontrol.testsupport.MutableClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

/** A session to a fake Mac that lists {@code jellyfin.v1}, with Home Control's Jellyfin (ADR 0011). */
class MacSessionJellyfinTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String KEY_REF = "0123456789abcdef";
    private static final MacTimings TIMINGS = new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofSeconds(30));
    /** A liveness ping every 200 ms, for the tests that drop the connection (see MacSessionTest). */
    private static final MacTimings LIVENESS = new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100),
            Duration.ofMillis(200));
    private static final Duration WAIT = Duration.ofSeconds(5);
    /** How long a test watches for something that must not happen. */
    private static final Duration NOTHING_WITHIN = Duration.ofMillis(300);

    /** The tile of {@code preview.json}. */
    private static final String EPISODE = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
    /** The code of {@code jellyfin-quick-connect.json}. */
    private static final String CODE = "482913";
    /** The server of {@code jellyfin.json}. */
    private static final Endpoint SERVER = new Endpoint(URI.create("http://jf.local:8096"),
            "4c2a9e1f7b3d4a6e8c0f2b4d6a8e0c2f", "b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b");
    /** Another server, told after what a test expects: the one sender keeps the order, so nothing came in between. */
    private static final Endpoint OTHER = new Endpoint(URI.create("http://jf.other:8096"),
            "0f1e2d3c4b5a69788796a5b4c3d2e1f0", SERVER.userId());

    private static final Logger APP = (Logger) LoggerFactory.getLogger("dev.andre.homecontrol");

    @TempDir
    Path dir;

    private FakeMacServer mac;
    private DeviceRegistry registry;
    private MacSession session;
    private final InMemoryDeviceSecrets secrets = new InMemoryDeviceSecrets();
    private final FakeHomeFeed feed = new FakeHomeFeed();
    private final FakeDevicePlayback playback = new FakeDevicePlayback();
    private final FakeJellyfinAccess access = new FakeJellyfinAccess();
    /** The clock of the Mac's limits; a test that moves it sets its own before the session starts. */
    private Clock clock = Clock.systemUTC();
    /** How the session starts an approval's call; a test that holds one back sets its own before the session starts. */
    private ThreadFactory approvalCalls = Thread.ofVirtual().factory();
    /** Lets a call that such a test holds back start; opened after every test, so no held thread outlives it. */
    private final CountDownLatch callsMayStart = new CountDownLatch(1);
    private boolean debugLogging;
    private Level levelBefore;

    @BeforeEach
    void startMac() throws IOException {
        mac = new FakeMacServer();
        registry = new JsonFileDeviceRegistry(dir.resolve("devices.json"));
        access.endpoint = Optional.of(SERVER);
    }

    /** Releases what a test holds back whatever the close does, so no parked thread outlives the test. */
    @AfterEach
    void closeEverything() {
        try {
            if (session != null) {
                session.close();
            }
        } finally {
            callsMayStart.countDown();
            access.releaseHolds();
            mac.close();
            if (debugLogging) {
                APP.setLevel(levelBefore);
            }
        }
    }

    /** What a test reads from the log is there, whatever level an earlier test in this JVM left behind. */
    private void logAtDebug() {
        levelBefore = APP.getLevel();
        debugLogging = true;
        APP.setLevel(Level.DEBUG);
    }

    private void started(HomeFeed rows, DevicePlayback plays, JellyfinAccess jellyfin, MacTimings timings) {
        Device device = new Device("mac", "Living Room Mac", DeviceKind.MAC, "127.0.0.1",
                Map.of("mac", Map.of(MacSettings.KEY_REF, KEY_REF, "certificateFingerprint", mac.fingerprint())),
                Instant.now());
        secrets.putDeviceSecret(MacSettings.secretName(KEY_REF), FakeMacServer.CLIENT_KEY);
        registry.save(device);
        session = new MacSession(device, properties(), timings, "0.42.0", registry, secrets,
                new MacContent(() -> rows, () -> plays, () -> jellyfin), clock, approvalCalls, state -> { }, () -> { });
        session.start();
        await().atMost(WAIT).until(() -> session.state().status() == DeviceStatus.CONNECTED);
    }

    private void started(MacTimings timings) {
        started(feed, playback, access, timings);
    }

    private void started() {
        started(TIMINGS);
    }

    private MacProperties properties() {
        return new MacProperties(true, mac.port(), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(30));
    }

    private static JsonNode fixture(String name) throws IOException {
        return JSON.readTree(Fixtures.read("mac/v1/" + name));
    }

    private static String code(long id) {
        return """
                {"type":"jellyfinQuickConnect","id":%d,"code":"%s"}""".formatted(id, CODE);
    }

    private static JsonNode tooMany(long id) {
        return JSON.readTree("""
                {"type":"jellyfinQuickConnectResult","id":%d,"ok":false,"reasonCode":"failed",\
                "reason":"Too many requests from this Mac"}""".formatted(id));
    }

    private static JsonNode approved(long id) {
        return JSON.readTree("""
                {"type":"jellyfinQuickConnectResult","id":%d,"ok":true}""".formatted(id));
    }

    private static JsonNode unreachable(long id) {
        return JSON.readTree("""
                {"type":"jellyfinQuickConnectResult","id":%d,"ok":false,"reasonCode":"unreachable",\
                "reason":"Jellyfin did not answer."}""".formatted(id));
    }

    private JsonNode nextResult() throws InterruptedException {
        return mac.nextFeedOrAnswer("jellyfinQuickConnectResult");
    }

    /** Waits until the endpoint was read once more than {@code before}: the sender has decided what to say. */
    private void readOnceMoreThan(int before) {
        await().atMost(WAIT).until(() -> access.endpointReads() > before);
    }

    /** Tells {@link #OTHER} and expects it next: nothing was said since the last {@code jellyfin} the test took. */
    private void nothingElseWasSaid() throws InterruptedException {
        access.endpoint = Optional.of(OTHER);
        access.changed();
        assertThat(mac.nextFeedOrAnswer("jellyfin").path("serverId").asString()).isEqualTo(OTHER.serverId());
    }

    /** Lines of {@code log} above DEBUG from {@link MacJellyfin} or the connection that hands it the Mac's messages. */
    private static List<String> aboveDebug(String log) {
        return log.lines()
                .filter(line -> line.contains("MacJellyfin") || line.contains("MacConnection"))
                .filter(line -> line.contains("INFO") || line.contains("WARN") || line.contains("ERROR"))
                .toList();
    }

    private static long lines(CapturedOutput output, String level, String text) {
        return output.getAll().lines().filter(line -> line.contains(level) && line.contains(text)).count();
    }

    /** Home Control shows the one tile {@code preview.json} asks about. */
    private void showsTheEpisode() {
        ContentItem episode = new ContentItem(EPISODE, "jellyfin", ContentKind.EPISODE, "The Long Way Home",
                "S2 E4 · Harbour Lights", null, List.of(), 0.62);
        feed.show(new FeedSnapshot(7, List.of(new FeedRail("jellyfin", "resume", "Continue watching",
                FeedRail.Status.READY, null, List.of(new FeedTile(episode, "Jellyfin", null, null))))));
    }

    private JsonNode previewed() throws Exception {
        mac.pushRaw(Fixtures.read("mac/v1/preview.json"));
        return mac.nextFeedOrAnswer("previewResult");
    }

    private static final DevicePlayback.Preview NO_APP_OPEN = new DevicePlayback.Preview(DevicePlayback.Playable.NO,
            null, null, "no Jellyfin app is open on Living Room Mac");

    @Test
    void aNoForATileOnlyAResolverCanJudgeIsAnsweredMaybe() throws Exception {
        showsTheEpisode();
        playback.preview = NO_APP_OPEN;
        started();

        assertThat(previewed()).isEqualTo(JSON.readTree("""
                {"type":"previewResult","id":5,"playable":"maybe"}"""));
    }

    @Test
    void aNoForATilePlanningAlreadyRefusedStaysNo() throws Exception {
        showsTheEpisode();
        playback.preview = NO_APP_OPEN;
        playback.playable.put(EPISODE, DevicePlayback.Playable.NO);
        started();

        JsonNode answer = previewed();
        assertThat(answer.path("playable").asString()).isEqualTo("no");
        assertThat(answer.path("label").asString()).isEqualTo("no Jellyfin app is open on Living Room Mac");
    }

    /**
     * A workflow's Cast tile: planning says {@code maybe} for any source's own reference, and only a Cast receiver
     * plays it. No Jellyfin session opening later changes that, so its {@code no} stays, with its reason.
     */
    @Test
    void aNoForATileOfAnotherSourceStaysNoWithItsReason() throws Exception {
        ContentItem cast = new ContentItem("cast-dinner", "workflows", ContentKind.VIDEO, "Dinner playlist", null,
                null, List.of(), null);
        feed.show(new FeedSnapshot(7, List.of(new FeedRail("workflows", "dinner", "Dinner", FeedRail.Status.READY,
                null, List.of(new FeedTile(cast, "Workflows", null, null))))));
        playback.preview = new DevicePlayback.Preview(DevicePlayback.Playable.NO, null, null,
                "Living Room Mac is not a Cast receiver");
        started();

        mac.pushRaw("""
                {"type":"preview","id":5,"source":"workflows","item":"cast-dinner"}""");

        JsonNode answer = mac.nextFeedOrAnswer("previewResult");
        assertThat(answer.path("playable").asString()).isEqualTo("no");
        assertThat(answer.path("label").asString()).isEqualTo("Living Room Mac is not a Cast receiver");
    }

    @Test
    void aYesStaysAsItIs() throws Exception {
        showsTheEpisode();
        started();

        assertThat(previewed()).isEqualTo(fixture("preview-result.json"));
    }

    @Test
    void helloListsJellyfinSecondWhenHomeControlHasIt() {
        started();
        assertThat(mac.lastHelloFeatures()).containsExactly("control.v1", "jellyfin.v1", "feed.v1", "requests.v1");
        session.close();

        started(feed, playback, null, TIMINGS);
        assertThat(mac.lastHelloFeatures()).containsExactly("control.v1", "feed.v1", "requests.v1");
        session.close();

        started(null, null, access, TIMINGS);
        assertThat(mac.lastHelloFeatures()).containsExactly("control.v1", "jellyfin.v1");
    }

    @Test
    void theMacIsToldTheServerAtOnceAsTheProtocolSpellsIt() throws Exception {
        started();

        assertThat(mac.nextFeedOrAnswer("jellyfin")).isEqualTo(fixture("jellyfin.json"));
        assertThat(access.subscribers()).isOne();
    }

    @Test
    void itIsToldAgainOnEveryChangeTheSameServerIncluded() throws Exception {
        started();
        mac.nextFeedOrAnswer("jellyfin");

        access.changed();
        access.changed();

        assertThat(mac.nextFeedOrAnswer("jellyfin")).isEqualTo(fixture("jellyfin.json"));
        assertThat(mac.nextFeedOrAnswer("jellyfin")).isEqualTo(fixture("jellyfin.json"));
        nothingElseWasSaid();
    }

    /**
     * Each "nothing is said" waits until the sender has read the endpoint and decided; whatever it sent then would
     * come before the next {@code jellyfin} the test expects, which holds more than any wait of 300 ms could.
     */
    @Test
    void withoutAServerNothingIsSaidUntilThereIsOne() throws Exception {
        access.endpoint = Optional.empty();
        started();
        readOnceMoreThan(0);

        access.endpoint = Optional.of(SERVER);
        access.changed();
        assertThat(mac.nextFeedOrAnswer("jellyfin")).isEqualTo(fixture("jellyfin.json"));

        // As a disconnect and a new connect in Setup do.
        access.endpoint = Optional.empty();
        int reads = access.endpointReads();
        access.changed();
        readOnceMoreThan(reads);
        access.endpoint = Optional.of(SERVER);
        access.changed();
        assertThat(mac.nextFeedOrAnswer("jellyfin")).isEqualTo(fixture("jellyfin.json"));
        nothingElseWasSaid();
    }

    /** Only a {@code MacJellyfin} subscribes, reads the endpoint or approves: none was made. */
    @Test
    void aMacWithoutJellyfinGetsNoneOfIt() {
        mac.welcomeWith("""
                {"type":"welcome","protocol":1,"mmc":{"version":"0.1.0","name":"M"},"features":["control.v1"]}""");
        started();

        mac.pushState("jellyfin-quick-connect.json");

        await().during(NOTHING_WITHIN).atMost(WAIT).until(() -> access.approved.isEmpty());
        assertThat(access.subscribers()).isZero();
        assertThat(access.endpointReads()).isZero();
    }

    @Test
    void approvesACodeAndSaysSo() throws Exception {
        started();

        mac.pushState("jellyfin-quick-connect.json");

        assertThat(nextResult()).isEqualTo(fixture("jellyfin-quick-connect-result-ok.json"));
        assertThat(access.approved).containsExactly(CODE);
        assertThat(access.within).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void aRefusalCarriesItsCodeAndReason() throws Exception {
        access.approval = new Approval.Refused(Refusal.APPROVAL_UNSUPPORTED,
                "Jellyfin refused Home Control's credential for approving codes.");
        started();

        mac.pushState("jellyfin-quick-connect.json");

        assertThat(nextResult()).isEqualTo(fixture("jellyfin-quick-connect-result-unsupported.json"));
    }

    @ParameterizedTest
    @CsvSource({"NOT_SIGNED_IN, notSignedIn", "UNREACHABLE, unreachable", "EXPIRED, expired", "FAILED, failed"})
    void everyRefusalHasItsCodeOnTheWireAndAReasonOfAtMost200(Refusal why, String wire) throws Exception {
        access.approval = new Approval.Refused(why, "x".repeat(250));
        started();

        mac.pushState("jellyfin-quick-connect.json");

        JsonNode answer = nextResult();
        assertThat(answer.path("ok").asBoolean()).isFalse();
        assertThat(answer.path("reasonCode").asString()).isEqualTo(wire);
        assertThat(answer.path("reason").asString()).isEqualTo("x".repeat(200));
    }

    @Test
    void aSecondCodeAtOnceIsRefusedAtOnce() throws Exception {
        access.hold = new CountDownLatch(1);
        started();

        mac.pushState("jellyfin-quick-connect.json");
        mac.pushRaw(code(4));

        assertThat(nextResult()).isEqualTo(tooMany(4));
        access.hold.countDown();
        assertThat(nextResult()).isEqualTo(fixture("jellyfin-quick-connect-result-ok.json"));
        assertThat(access.approved).containsExactly(CODE);
    }

    @Test
    void atMostTenCodesAMinute() throws Exception {
        MutableClock moved = MutableClock.at(Instant.parse("2026-12-13T20:00:00Z"));
        clock = moved;
        started();

        for (int id = 1; id <= MacJellyfin.MAX_A_MINUTE; id++) {
            mac.pushRaw(code(id));
            assertThat(nextResult()).isEqualTo(approved(id));
        }
        mac.pushRaw(code(11));
        assertThat(nextResult()).isEqualTo(tooMany(11));

        moved.advance(Duration.ofSeconds(61));
        mac.pushRaw(code(12));
        assertThat(nextResult()).isEqualTo(approved(12));
        assertThat(access.approved).hasSize(MacJellyfin.MAX_A_MINUTE + 1);
    }

    /** The limits are the Mac's, not a connection's: a Mac dialled again a second after it dropped has no new ten. */
    @Test
    void aNewConnectionBringsNoNewAllowance() throws Exception {
        MutableClock moved = MutableClock.at(Instant.parse("2026-12-13T20:00:00Z"));
        clock = moved;
        started(LIVENESS);
        mac.nextFeedOrAnswer("jellyfin");
        for (int id = 1; id <= MacJellyfin.MAX_A_MINUTE; id++) {
            mac.pushRaw(code(id));
            assertThat(nextResult()).isEqualTo(approved(id));
        }

        mac.dropConnections();
        await().atMost(WAIT).until(() -> mac.hellos() == 2);
        assertThat(mac.nextFeedOrAnswer("jellyfin")).isNotNull(); // the new connection's MacJellyfin runs

        mac.pushRaw(code(11));
        assertThat(nextResult()).isEqualTo(tooMany(11));
        moved.advance(Duration.ofSeconds(61));
        mac.pushRaw(code(12));
        assertThat(nextResult()).isEqualTo(approved(12));
    }

    @Test
    void aPortThatTakesTooLongIsAnsweredUnreachable() throws Exception {
        access.hold = new CountDownLatch(1); // released only after the test: the interrupt ends the wait
        started(new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofSeconds(30),
                Duration.ofMillis(200)));
        long start = System.nanoTime();

        mac.pushState("jellyfin-quick-connect.json");

        assertThat(nextResult()).isEqualTo(JSON.readTree("""
                {"type":"jellyfinQuickConnectResult","id":3,"ok":false,"reasonCode":"unreachable",\
                "reason":"Jellyfin did not answer."}"""));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        await().atMost(WAIT).until(() -> access.interrupted);
    }

    /**
     * The Mac hears {@code unreachable}, but Jellyfin may have approved the code all the same, so the log says so. The
     * fake approves once it is interrupted: Jellyfin granted it after all, and that leaves a line of its own.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anApprovalWithoutAVerdictInTimeIsLoggedAsPerhapsApproved(CapturedOutput output) throws Exception {
        logAtDebug();
        access.hold = new CountDownLatch(1); // released only after the test: the interrupt ends the wait
        started(new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofSeconds(30),
                Duration.ofMillis(200)));

        mac.pushState("jellyfin-quick-connect.json");

        assertThat(nextResult().path("reasonCode").asString()).isEqualTo("unreachable");
        await().atMost(WAIT).until(() -> lines(output, "INFO", "after it was answered unreachable") == 1);
        assertThat(output.getAll().lines().filter(line -> line.contains("MacJellyfin") && line.contains("INFO")))
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).contains("request 3").contains("Living Room Mac")
                        .doesNotContain(CODE))
                .anySatisfy(line -> assertThat(line).contains("may still have approved"));
    }

    /**
     * A call whose thread has not started it when the wait gives up never asks Jellyfin, and the wait frees its slot:
     * the Mac's next code is let in, not refused as one too many for as long as the session runs. It has the same
     * 200 ms, so on a stalled machine it may be answered unreachable instead of approved: either means it was let in.
     */
    @Test
    void aCallThatHadNotStartedWhenTheWaitGaveUpLeavesTheSlotFree() throws Exception {
        CountDownLatch firstCallReturned = new CountDownLatch(1);
        approvalCalls = call -> Thread.ofVirtual().unstarted(() -> {
            try {
                callsMayStart.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            call.run();
            firstCallReturned.countDown();
        });
        started(new MacTimings(Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofSeconds(30),
                Duration.ofMillis(200)));

        mac.pushState("jellyfin-quick-connect.json");
        assertThat(nextResult().path("reasonCode").asString()).isEqualTo("unreachable");
        callsMayStart.countDown();
        await().atMost(WAIT).until(() -> firstCallReturned.getCount() == 0);
        assertThat(access.approved).isEmpty(); // request 3's call asked Jellyfin nothing

        mac.pushRaw(code(4));
        assertThat(nextResult()).isIn(approved(4), unreachable(4));
    }

    @Test
    void theMacsAppIsLinkedToThisMac() {
        started();

        mac.pushState("jellyfin-client.json");

        await().atMost(WAIT).until(() -> !access.linked.isEmpty());
        assertThat(access.linked)
                .containsExactly("mac e1d2c3b4a5968778695a4b3c2d1e0f9a b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b");
    }

    /** The slot is free before the warning is logged, so the second announcement is taken, not dropped. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void anotherUsersAppIsWarnedAboutOncePerConnection(CapturedOutput output) {
        logAtDebug();
        access.link = Link.ANOTHER_USER;
        started();

        mac.pushState("jellyfin-client.json");
        await().atMost(WAIT).until(() -> lines(output, "WARN", "another Jellyfin user") == 1);
        mac.pushState("jellyfin-client.json");

        await().atMost(WAIT).until(() -> access.linked.size() == 2);
        await().during(NOTHING_WITHIN).atMost(WAIT).until(() -> lines(output, "WARN", "another Jellyfin user") == 1);
    }

    /** One announcement at a time: one that comes while a link is under way is dropped, never queued. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aSecondAnnouncementDuringALinkIsDropped(CapturedOutput output) {
        logAtDebug();
        access.linkHold = new CountDownLatch(1);
        started();
        mac.pushState("jellyfin-client.json");
        await().atMost(WAIT).until(() -> access.linked.size() == 1);

        mac.pushState("jellyfin-client.json");
        await().atMost(WAIT).until(() -> output.getAll().contains(
                "Dropped Living Room Mac's report of its Jellyfin app: too many"));
        access.linkHold.countDown();

        await().atMost(WAIT).until(() -> lines(output, "INFO", "Linked the Jellyfin app") == 1);
        assertThat(access.linked).hasSize(1);
    }

    /** Each link is logged after its slot is free: the next announcement is limited by the minute alone. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void atMostTenAnnouncementsAMinute(CapturedOutput output) {
        logAtDebug();
        started();

        for (int linked = 1; linked <= MacJellyfin.MAX_A_MINUTE; linked++) {
            mac.pushState("jellyfin-client.json");
            int expected = linked;
            await().atMost(WAIT).until(() -> lines(output, "INFO", "Linked the Jellyfin app") == expected);
        }
        mac.pushState("jellyfin-client.json");

        await().during(NOTHING_WITHIN).atMost(WAIT)
                .until(() -> access.linked.size() == MacJellyfin.MAX_A_MINUTE);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void noLogLineNamesACode(CapturedOutput output) throws Exception {
        logAtDebug();
        started();

        mac.pushState("jellyfin-quick-connect.json");
        assertThat(nextResult().path("ok").asBoolean()).isTrue();

        access.approval = new Approval.Refused(Refusal.EXPIRED, "Jellyfin no longer knows this code.");
        mac.pushRaw(code(4));
        assertThat(nextResult().path("reasonCode").asString()).isEqualTo("expired");

        access.approval = new Approval.Approved();
        access.hold = new CountDownLatch(1);
        mac.pushRaw(code(5));
        mac.pushRaw(code(6));
        assertThat(nextResult()).isEqualTo(tooMany(6));
        access.hold.countDown();
        assertThat(nextResult()).isEqualTo(approved(5));

        assertThat(access.approved).hasSize(3);
        assertThat(output.getAll()).contains("request 6").doesNotContain(CODE);
        // A granted approval leaves a trail; a refusal and a limit refusal do not.
        assertThat(output.getAll().lines().filter(line -> line.contains("MacJellyfin") && line.contains("INFO")))
                .hasSize(2)
                .allSatisfy(line -> assertThat(line).contains("Living Room Mac").doesNotContain(CODE))
                .anySatisfy(line -> assertThat(line).contains("request 3"))
                .anySatisfy(line -> assertThat(line).contains("request 5"));
    }

    /** A library's message may repeat the call it failed on, code included: the log names the exception's class. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aPortThatThrowsWithTheCodeInItsMessageLeavesNoCodeInTheLog(CapturedOutput output) throws Exception {
        logAtDebug();
        access.failure = new IllegalStateException("POST /QuickConnect/Authorize?code=" + CODE + " failed");
        started();

        mac.pushState("jellyfin-quick-connect.json");

        assertThat(nextResult()).isEqualTo(JSON.readTree("""
                {"type":"jellyfinQuickConnectResult","id":3,"ok":false,"reasonCode":"failed",\
                "reason":"Home Control could not approve the code."}"""));
        await().atMost(WAIT).until(() -> lines(output, "WARN", "IllegalStateException") == 1);
        assertThat(output.getAll()).contains("request 3").doesNotContain(CODE);
    }

    @Test
    void aNewConnectionIsToldAgainAndTheOldOneStopsListening() throws Exception {
        started(LIVENESS);
        mac.nextFeedOrAnswer("jellyfin");

        mac.dropConnections();

        await().atMost(WAIT).until(() -> mac.hellos() == 2);
        assertThat(mac.nextFeedOrAnswer("jellyfin")).isEqualTo(fixture("jellyfin.json"));
        assertThat(access.subscribers()).isOne();
    }

    @Test
    void closingTheSessionStopsListening() throws Exception {
        started();
        mac.nextFeedOrAnswer("jellyfin");

        session.close();

        assertThat(access.subscribers()).isZero();
    }

    /**
     * The hold is released only once the session has let the first connection go. The close does not interrupt the
     * approval under way, and its slot stays taken until the call ends, for the next connection too. Jellyfin may then
     * grant the code all the same: that leaves an INFO line, a refusal nothing above DEBUG. The session's own INFO
     * about the loss is not this test's, nor is the INFO of the next connection's approval.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void aConnectionThatClosesDuringAnApprovalGetsNoAnswerAndTheNextOneWorks(boolean granted, CapturedOutput output)
            throws Exception {
        logAtDebug();
        access.hold = new CountDownLatch(1);
        if (!granted) {
            access.approval = new Approval.Refused(Refusal.EXPIRED, "Jellyfin no longer knows this code.");
        }
        started(LIVENESS);
        mac.nextFeedOrAnswer("jellyfin");
        mac.pushState("jellyfin-quick-connect.json");
        await().atMost(WAIT).until(() -> access.approved.size() == 1);

        mac.dropConnections();
        await().atMost(WAIT).until(() -> mac.hellos() == 2);
        assertThat(mac.nextFeedOrAnswer("jellyfin")).isNotNull(); // the new connection's MacJellyfin runs
        mac.pushRaw(code(4));
        assertThat(nextResult()).isEqualTo(tooMany(4));
        access.hold.countDown();

        await().atMost(WAIT).until(() -> output.getAll().contains(granted
                ? "Approved the code of Quick Connect request 3" : "Dropped Quick Connect request 3"));
        String whileItClosed = output.getAll();
        access.approval = new Approval.Approved();
        mac.pushRaw(code(5));
        assertThat(nextResult()).isEqualTo(approved(5)); // nothing was said about request 3 before it
        assertThat(access.interrupted).isFalse();
        if (granted) {
            assertThat(aboveDebug(whileItClosed)).singleElement().satisfies(line -> assertThat(line)
                    .contains("INFO").contains("request 3").contains("Living Room Mac").contains("closed")
                    .doesNotContain(CODE));
        } else {
            assertThat(aboveDebug(whileItClosed)).isEmpty();
        }
        assertThat(whileItClosed.lines().filter(line -> line.contains("MacSession"))
                .filter(line -> line.contains("WARN") || line.contains("ERROR"))).isEmpty();
    }

    /**
     * Setup's settings file is written through an interruptible channel, so a link under way when the connection
     * closes fails with the close's interrupt, as the fake's hold does. That is a drop, not a failure.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aConnectionThatClosesDuringALinkDropsItQuietly(CapturedOutput output) throws Exception {
        logAtDebug();
        access.linkHold = new CountDownLatch(1); // released only after the test: the close's interrupt ends the wait
        started(LIVENESS);
        mac.nextFeedOrAnswer("jellyfin");
        mac.pushState("jellyfin-client.json");
        await().atMost(WAIT).until(() -> access.linked.size() == 1);

        mac.dropConnections();

        await().atMost(WAIT).until(() -> access.linkInterrupted);
        await().atMost(WAIT).until(() -> output.getAll().contains("Linking Living Room Mac's Jellyfin app failed")
                || output.getAll().contains("Dropped Living Room Mac's report of its Jellyfin app: the connection"));
        assertThat(aboveDebug(output.getAll())).isEmpty();
    }

    /**
     * Setup's Jellyfin connect and disconnect call their listeners in a plain loop after saving: one that throws
     * would fail the request and skip the listeners after it. The loop runs over a copy, so it may still call a
     * listener whose session has let go.
     */
    @Test
    void aChangeReportedWhileTheMacIsGoneThrowsNothingAtWhoeverMadeIt() throws Exception {
        started(LIVENESS);
        mac.nextFeedOrAnswer("jellyfin");
        Runnable firstListener = access.everSubscribed.getFirst();

        mac.refuseConnections(true);
        assertThatCode(access::changed).doesNotThrowAnyException();

        await().atMost(WAIT).until(() -> session.state().status() != DeviceStatus.CONNECTED);
        assertThatCode(access::changed).doesNotThrowAnyException();
        assertThatCode(firstListener::run).doesNotThrowAnyException();

        session.close();
        assertThatCode(access::changed).doesNotThrowAnyException();
        assertThatCode(firstListener::run).doesNotThrowAnyException();
        assertThat(access.subscribers()).isZero();
    }
}
