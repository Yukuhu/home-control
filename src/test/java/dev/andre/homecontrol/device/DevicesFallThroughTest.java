package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.CastAppQuery;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStateChangedEvent;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.NowPlaying;
import dev.andre.homecontrol.core.PlaybackState;
import dev.andre.homecontrol.core.UnsupportedActionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The fall-through rules of stop and query, and the per-connect state generations. */
class DevicesFallThroughTest {

    private static final CastAppQuery MDX = new CastAppQuery("233637DE", "urn:x-cast:com.google.youtube.mdx",
            Map.of("type", "getMdxSessionStatus"), "mdxSessionStatus");

    @TempDir
    Path dir;

    private final List<Object> published = new CopyOnWriteArrayList<>();
    private final StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false,
            Capability.CAST_RECEIVER, Capability.VOLUME);
    private final StubAdapter upnp = new StubAdapter("upnp", DeviceKind.UPNP, true, false,
            Capability.MEDIA_RENDERER, Capability.VOLUME);
    private final StubAdapter remote = new StubAdapter("remote", DeviceKind.ANDROID_TV, false, false,
            Capability.REMOTE_KEYS);
    private DeviceRegistry registry;
    private Devices devices;

    @BeforeEach
    void setUp() {
        registry = new JsonFileDeviceRegistry(dir.resolve("devices.json"));
        devices = Devices.assemble(registry, List.of(cast, upnp, remote), published::add);
    }

    @AfterEach
    void tearDown() {
        devices.close();
    }

    private void register(String... adapterIds) {
        Map<String, Map<String, String>> adapters = new LinkedHashMap<>();
        for (String adapterId : adapterIds) {
            adapters.put(adapterId, Map.of());
        }
        registry.save(new Device("tv", "TV", DeviceKind.CAST, "10.0.0.31", adapters, Instant.now()));
    }

    @Test
    void aStopNobodyCouldSendGivesTheFirstOfflineReasonOverTheLastUnsupportedOne() {
        register("cast", "upnp");
        devices.start();
        cast.handles.get("tv").failure = new DeviceOfflineException("cast is gone");
        upnp.handles.get("tv").failure = new UnsupportedActionException("upnp cannot");

        var stop = new Action.Stop();
        DeviceCommands commands = devices.commands();
        assertThatThrownBy(() -> commands.execute("tv", stop))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("cast is gone");
    }

    @Test
    void aStopEveryAdapterCannotDoGivesTheLastUnsupportedReason() {
        register("cast", "upnp");
        devices.start();
        cast.handles.get("tv").failure = new UnsupportedActionException("first reason");
        upnp.handles.get("tv").failure = new UnsupportedActionException("last reason");

        var stop = new Action.Stop();
        DeviceCommands commands = devices.commands();
        assertThatThrownBy(() -> commands.execute("tv", stop))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage("last reason");
    }

    @Test
    void aStopWithoutLiveHandlesIsOffline() {
        register("cast", "upnp");
        // not started: no handles

        var stop = new Action.Stop();
        DeviceCommands commands = devices.commands();
        assertThatThrownBy(() -> commands.execute("tv", stop))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("TV is not connected");
    }

    @Test
    void aStopNoAdapterDeclaresIsPlainlyUnsupported() {
        register("remote");
        devices.start();

        var stop = new Action.Stop();
        DeviceCommands commands = devices.commands();
        assertThatThrownBy(() -> commands.execute("tv", stop))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage("TV cannot stop playback");
        assertThat(remote.handles.get("tv").executed).isEmpty();
    }

    private static DeviceState playing(PlaybackState playback) {
        return DeviceState.initial().withStatus(DeviceStatus.CONNECTED)
                .withNowPlaying(new NowPlaying("Song", playback, 1.0, null));
    }

    static Stream<Action> pauseAndResume() {
        return Stream.of(new Action.Pause(), new Action.Resume());
    }

    /** A TV that is both: the receiver has nothing to pause, so its renderer is asked. */
    @ParameterizedTest
    @MethodSource("pauseAndResume")
    void aReceiverWithNothingCastingHandsPauseAndResumeToTheRenderer(Action action) {
        register("cast", "upnp");
        devices.start();
        cast.handles.get("tv").failure = new UnsupportedActionException("nothing is casting");

        devices.commands().execute("tv", action);

        assertThat(upnp.handles.get("tv").executed).containsExactly(action);
    }

    /** An idle renderer answers "no" itself, or starts its old title again: what plays is asked first. */
    @ParameterizedTest
    @MethodSource("pauseAndResume")
    void pauseAndResumeGoToTheAdapterThatReportsSomethingPlaying(Action action) {
        register("upnp", "cast");
        devices.start();
        cast.handles.get("tv").state = playing(PlaybackState.PAUSED);

        devices.commands().execute("tv", action);

        assertThat(cast.handles.get("tv").executed).containsExactly(action);
        assertThat(upnp.handles.get("tv").executed).isEmpty();
    }

    /** A title left paused on one side says nothing about the other: pause is for what plays, resume for what waits. */
    @ParameterizedTest
    @CsvSource({"cast, upnp, PLAYING", "upnp, cast, PLAYING", "cast, upnp, BUFFERING", "upnp, cast, BUFFERING"})
    void pauseGoesToTheSideThatPlaysAndResumeToTheSideThatIsPaused(String first, String second, PlaybackState active) {
        var pause = new Action.Pause();
        var resume = new Action.Resume();
        register(first, second);
        devices.start();
        upnp.handles.get("tv").state = playing(PlaybackState.PAUSED);
        cast.handles.get("tv").state = playing(active);

        devices.commands().execute("tv", pause);
        devices.commands().execute("tv", resume);

        assertThat(cast.handles.get("tv").executed).containsExactly(pause);
        assertThat(upnp.handles.get("tv").executed).containsExactly(resume);
    }

    /** Resuming what plays already changes nothing; resuming the idle side would start its old title over it. */
    @ParameterizedTest
    @EnumSource(value = PlaybackState.class, names = {"PLAYING", "BUFFERING"})
    void resumeGoesToTheSideThatPlaysRatherThanToTheIdleOne(PlaybackState active) {
        var resume = new Action.Resume();
        register("upnp", "cast");
        devices.start();
        upnp.handles.get("tv").state = playing(PlaybackState.IDLE);
        cast.handles.get("tv").state = playing(active);

        devices.commands().execute("tv", resume);

        assertThat(cast.handles.get("tv").executed).containsExactly(resume);
        assertThat(upnp.handles.get("tv").executed).isEmpty();
    }

    @Test
    void withNothingOrEverythingPlayingPauseKeepsTheAdaptersOrder() {
        var pause = new Action.Pause();
        register("upnp", "cast");
        devices.start();

        devices.commands().execute("tv", pause);
        upnp.handles.get("tv").state = playing(PlaybackState.PLAYING);
        cast.handles.get("tv").state = playing(PlaybackState.PLAYING);
        devices.commands().execute("tv", pause);

        assertThat(upnp.handles.get("tv").executed).containsExactly(pause, pause);
        assertThat(cast.handles.get("tv").executed).isEmpty();
    }

    /** What plays is asked first; anything else about a command stays in the adapters' order. */
    @Test
    void theVolumeDoesNotFollowWhatPlays() {
        register("upnp", "cast");
        devices.start();
        cast.handles.get("tv").state = playing(PlaybackState.PLAYING);

        devices.commands().execute("tv", new Action.SetVolume(20));

        assertThat(upnp.handles.get("tv").executed).containsExactly(new Action.SetVolume(20));
        assertThat(cast.handles.get("tv").executed).isEmpty();
    }

    @Test
    void anOfflineOrUnsupportedCastAdapterHandsTheQuestionToTheNextOne() {
        StubAdapter second = new StubAdapter("cast2", DeviceKind.CAST, true, false, Capability.CAST_RECEIVER);
        StubAdapter third = new StubAdapter("cast3", DeviceKind.CAST, true, false, Capability.CAST_RECEIVER);
        devices.close();
        devices = Devices.assemble(registry, List.of(cast, second, third), published::add);
        register("cast", "cast2", "cast3");
        devices.start();
        cast.handles.get("tv").failure = new DeviceOfflineException("cast is gone");
        second.handles.get("tv").failure = new UnsupportedActionException("cast2 cannot");
        third.handles.get("tv").answer = Map.of("type", "mdxSessionStatus");

        assertThat(devices.commands().query("tv", MDX)).isEqualTo(Map.of("type", "mdxSessionStatus"));

        third.handles.get("tv").failure = new UnsupportedActionException("cast3 cannot");
        DeviceCommands commands = devices.commands();
        assertThatThrownBy(() -> commands.query("tv", MDX))
                .isInstanceOf(DeviceOfflineException.class)
                .hasMessage("cast is gone");

        cast.handles.get("tv").failure = new UnsupportedActionException("cast cannot");
        assertThatThrownBy(() -> commands.query("tv", MDX))
                .isInstanceOf(UnsupportedActionException.class)
                .hasMessage("cast3 cannot");
    }

    @Test
    void aHandleOfAClosedConnectReportingLateIsIgnored() {
        register("cast");
        devices.start();
        StubAdapter.StubHandle first = cast.handles.get("tv");
        devices.enrollment().adopt(registry.findById("tv").orElseThrow());
        StubAdapter.StubHandle second = cast.handles.get("tv");
        assertThat(second).isNotSameAs(first);
        published.clear();

        first.report(DeviceState.initial().withStatus(DeviceStatus.DISCONNECTED));

        assertThat(published).isEmpty();
        assertThat(devices.queries().state("tv").status()).isEqualTo(DeviceStatus.CONNECTED);

        second.report(DeviceState.initial().withStatus(DeviceStatus.DISCONNECTED));

        assertThat(published).singleElement().isInstanceOfSatisfying(DeviceStateChangedEvent.class, event -> {
            assertThat(event.deviceId()).isEqualTo("tv");
            assertThat(event.state().status()).isEqualTo(DeviceStatus.DISCONNECTED);
        });
        assertThat(devices.queries().state("tv").status()).isEqualTo(DeviceStatus.DISCONNECTED);
    }

    @Test
    void generatedIdsNeverStartOrEndWithADash() {
        assertThat(DeviceMatching.uniqueId(List.of(), "upnp", "[FE80::1]")).isEqualTo("upnp-fe80-1");
        assertThat(DeviceMatching.uniqueId(List.of(), "upnp", "10.0.0.5")).isEqualTo("upnp-10-0-0-5");
    }

    /** A Cast adapter whose live connection answers no receiver-app questions: it offers no {@code ReceiverApps}. */
    private static StubAdapter castWithoutReceiverApps() {
        return new StubAdapter("cast0", DeviceKind.CAST, true, false, Capability.CAST_RECEIVER) {
            @Override
            public DeviceHandle connect(Device device, Consumer<DeviceState> onChange) {
                DeviceState connected = DeviceState.initial().withStatus(DeviceStatus.CONNECTED);
                onChange.accept(connected);
                return new DeviceHandle() {
                    @Override
                    public DeviceState state() {
                        return connected;
                    }

                    @Override
                    public void execute(Action action) {
                        // Receiver-app questions are what these tests look at.
                    }

                    @Override
                    public void close() {
                        // Nothing to release.
                    }
                };
            }
        };
    }

    @Test
    void aCastConnectionWithoutReceiverAppsHandsTheQuestionToTheNextOne() {
        devices.close();
        devices = Devices.assemble(registry, List.of(castWithoutReceiverApps(), cast), published::add);
        register("cast0", "cast");
        devices.start();
        cast.handles.get("tv").answer = Map.of("type", "mdxSessionStatus");

        assertThat(devices.commands().query("tv", MDX)).isEqualTo(Map.of("type", "mdxSessionStatus"));
    }

    @Test
    void aCastConnectionWithoutReceiverAppsCannotBeAskedAlone() {
        devices.close();
        devices = Devices.assemble(registry, List.of(castWithoutReceiverApps()), published::add);
        register("cast0");
        devices.start();
        DeviceCommands commands = devices.commands();

        assertThatThrownBy(() -> commands.query("tv", MDX))
                .isInstanceOf(UnsupportedActionException.class).hasMessage("TV cannot ask receiver apps");
    }
}
