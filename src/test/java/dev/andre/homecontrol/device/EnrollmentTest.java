package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceAdapter;
import dev.andre.homecontrol.core.DeviceDiscoveredEvent;
import dev.andre.homecontrol.core.DeviceForgottenEvent;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceMovedEvent;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceStateChangedEvent;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.core.LearnedSettings;
import dev.andre.homecontrol.core.StoredPairingKeys;
import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

class EnrollmentTest {

    @TempDir
    Path dir;

    private final List<Object> published = new CopyOnWriteArrayList<>();
    /** Runs on each event as it is published, before {@link #published} records it. */
    private volatile Consumer<Object> onPublish = event -> {
    };
    private final ExecutorService background = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stop() {
        background.shutdownNow();
    }

    private void publish(Object event) {
        onPublish.accept(event);
        published.add(event);
    }

    private record Wiring(DeviceRegistry registry, DeviceConnections connections, Enrollment enrollment,
                          RegistryLock lock) {
    }

    private Wiring wire(Function<String, Optional<InetAddress>> resolver, DeviceAdapter... adapters) {
        return wire(StoredPairingKeys.NONE, resolver, adapters);
    }

    private Wiring wire(StoredPairingKeys pairingKeys, Function<String, Optional<InetAddress>> resolver,
                        DeviceAdapter... adapters) {
        return wire(new JsonFileDeviceRegistry(dir.resolve("devices.json")), pairingKeys, resolver, adapters);
    }

    private Wiring wire(DeviceRegistry registry, Function<String, Optional<InetAddress>> resolver,
                        DeviceAdapter... adapters) {
        return wire(registry, StoredPairingKeys.NONE, resolver, adapters);
    }

    private Wiring wire(DeviceRegistry registry, StoredPairingKeys pairingKeys,
                        Function<String, Optional<InetAddress>> resolver, DeviceAdapter... adapters) {
        Map<String, DeviceAdapter> byId = new LinkedHashMap<>();
        for (DeviceAdapter adapter : adapters) {
            byId.put(adapter.id(), adapter);
        }
        RegistryLock lock = new RegistryLock();
        AdapterSettingsStore settings = new AdapterSettingsStore(registry, byId, lock);
        DeviceConnections connections = new DeviceConnections(byId, this::publish, settings::updateAdapterSettings);
        return new Wiring(registry, connections,
                new Enrollment(registry, byId, pairingKeys, connections, lock, this::publish, resolver), lock);
    }

    /** A registry on a disk with room for {@link #roomFor} writes, at first any: then writes fail, reads work. */
    private static final class FullDisk implements DeviceRegistry {

        private final DeviceRegistry files;
        private final AtomicInteger room = new AtomicInteger(Integer.MAX_VALUE);

        FullDisk(DeviceRegistry files) {
            this.files = files;
        }

        void roomFor(int writes) {
            room.set(writes);
        }

        @Override
        public List<Device> findAll() {
            return files.findAll();
        }

        @Override
        public boolean exists() {
            return files.exists();
        }

        @Override
        public Optional<Device> findById(String id) {
            return files.findById(id);
        }

        @Override
        public Optional<Device> first() {
            return files.first();
        }

        @Override
        public void save(Device device) {
            write();
            files.save(device);
        }

        @Override
        public void delete(String id) {
            write();
            files.delete(id);
        }

        @Override
        public void replace(Collection<Device> saved, Collection<String> deleted) {
            write();
            files.replace(saved, deleted);
        }

        private void write() {
            if (room.getAndUpdate(left -> Math.max(0, left - 1)) == 0) {
                throw new IllegalStateException("No space left on device");
            }
        }
    }

    private static Device device(String id, String adapterId, String host) {
        return new Device(id, id, DeviceKind.ANDROID_TV, host, Map.of(adapterId, Map.of()), Instant.EPOCH);
    }

    /** A resolver that holds the first lookup until {@code answer} opens, and knows no host. */
    private static Function<String, Optional<InetAddress>> heldResolver(CountDownLatch resolving, CountDownLatch answer) {
        return host -> {
            resolving.countDown();
            try {
                answer.await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
            return Optional.empty();
        };
    }

    @Test
    void attachResolvesWithoutHoldingTheLock() throws Exception {
        CountDownLatch resolving = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        Wiring wiring = wire(heldResolver(resolving, answer), webos);
        wiring.registry().save(device("other", "webos", "10.0.0.9"));
        Future<Device> attaching = background.submit(() ->
                wiring.enrollment().attach("tv.lan", "TV", DeviceKind.WEBOS, "webos", _ -> Map.of("keyRef", "r")));
        assertThat(resolving.await(5, TimeUnit.SECONDS)).isTrue();

        wiring.enrollment().forget("other");

        assertThat(wiring.registry().findById("other")).isEmpty();
        answer.countDown();
        assertThat(attaching.get(5, TimeUnit.SECONDS).adapterSettings("webos")).containsEntry("keyRef", "r");
    }

    @Test
    void aHostAddedWhileResolvingIsComparedByName() throws Exception {
        CountDownLatch resolving = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        StubAdapter androidtv = new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, false);
        Wiring wiring = wire(heldResolver(resolving, answer), webos, androidtv);
        Future<Device> attaching = background.submit(() ->
                wiring.enrollment().attach("10.0.0.7", "TV", DeviceKind.WEBOS, "webos", _ -> Map.of()));
        assertThat(resolving.await(5, TimeUnit.SECONDS)).isTrue();
        wiring.enrollment().adopt(device("shield", "androidtv", "10.0.0.7"));

        answer.countDown();

        assertThat(attaching.get(5, TimeUnit.SECONDS).id()).isEqualTo("shield");
        assertThat(wiring.registry().findAll()).hasSize(1);
    }

    @Test
    void attachMakesTheSettingsUnderTheLockFromThoseTheDeviceAtTheHostHas() {
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        Wiring wiring = wire(HostAddresses::lookup, webos);
        wiring.registry().save(new Device("tv", "Living Room", DeviceKind.WEBOS, "10.0.0.7",
                Map.of("webos", Map.of("keyRef", "r", "mac", "aa:bb:cc:dd:ee:ff")), Instant.EPOCH));
        AtomicBoolean underTheLock = new AtomicBoolean();
        List<Map<String, String>> seen = new CopyOnWriteArrayList<>();
        UnaryOperator<Map<String, String>> pairing = current -> {
            underTheLock.set(Thread.holdsLock(wiring.lock()));
            seen.add(current);
            return Map.of("keyRef", current.getOrDefault("keyRef", "new"));
        };

        Device again = wiring.enrollment().attach("10.0.0.7", "LG", DeviceKind.WEBOS, "webos", pairing);
        Device added = wiring.enrollment().attach("10.0.0.8", "LG", DeviceKind.WEBOS, "webos", pairing);

        assertThat(underTheLock).isTrue();
        assertThat(seen).containsExactly(Map.of("keyRef", "r", "mac", "aa:bb:cc:dd:ee:ff"), Map.of());
        assertThat(again.adapterSettings("webos")).isEqualTo(Map.of("keyRef", "r", "mac", "aa:bb:cc:dd:ee:ff"));
        assertThat(added.adapterSettings("webos")).isEqualTo(Map.of("keyRef", "new"));
    }

    @Test
    void aPairingPicksItsDeviceUnderTheLockAndLandsOnItKeepingItsOtherAdapters() {
        StubAdapter androidtv = new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, true);
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, androidtv, cast);
        wiring.registry().save(new Device("shield", "Living Room", DeviceKind.ANDROID_TV, "10.0.0.20",
                Map.of("androidtv", Map.of("certificateFingerprint", "AA"),
                        "cast", Map.of("host", "10.0.0.20", "port", "8009")), Instant.EPOCH));
        AtomicBoolean underTheLock = new AtomicBoolean();

        Device landed = wiring.enrollment().adoptPaired(registered -> {
            underTheLock.set(Thread.holdsLock(wiring.lock()));
            Device known = registered.getFirst();
            return new Device(known.id(), known.name(), known.kind(), "10.0.0.30",
                    Map.of("androidtv", Map.of("certificateFingerprint", "AA")), Instant.EPOCH);
        });

        assertThat(underTheLock).isTrue();
        assertThat(wiring.registry().findAll()).containsExactly(landed);
        assertThat(landed).extracting(Device::name, Device::host, device -> device.adapters().keySet())
                .containsExactly("Living Room", "10.0.0.30", Set.of("androidtv", "cast"));
        assertThat(androidtv.handles).containsOnlyKeys("shield");
    }

    /** The certificate {@link #shieldAt} was paired with, as a proof made with it names it. */
    private static final Map<String, String> PROVED_WITH_AA = Map.of("certificateFingerprint", "AA");

    private static Device shieldAt(String id, String host) {
        return new Device(id, "Living Room", DeviceKind.ANDROID_TV, host,
                Map.of("androidtv", Map.of("port", "6466", "certificateFingerprint", "AA"),
                        "cast", Map.of("host", host, "port", "8009")), Instant.EPOCH);
    }

    @Test
    void aDeviceItsAdapterProvedAtANewAddressIsMovedThereAndReconnected() {
        StubAdapter androidtv = new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, true);
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, androidtv, cast);
        wiring.enrollment().adopt(shieldAt("shield", "10.0.0.20"));
        StubAdapter.StubHandle before = androidtv.handles.get("shield");

        wiring.enrollment().onMoved(new DeviceMovedEvent("shield", "androidtv", "10.0.0.20", "10.0.0.30",
                Map.of("port", "6467"), PROVED_WITH_AA));

        assertThat(wiring.registry().findAll()).singleElement()
                .extracting(Device::name, Device::host, device -> device.adapterSettings("androidtv"),
                        device -> device.adapterSettings("cast"))
                .containsExactly("Living Room", "10.0.0.30", Map.of("port", "6467", "certificateFingerprint", "AA"),
                        Map.of("host", "10.0.0.20", "port", "8009"));
        assertThat(before.closed).isTrue();
        assertThat(wiring.connections().handles("shield"))
                .containsOnlyKeys("androidtv", "cast")
                .containsEntry("androidtv", androidtv.handles.get("shield"))
                .doesNotContainValue(before);
    }

    @Test
    void aProofThatNoLongerFitsTheRegistryMovesNothing() {
        StubAdapter androidtv = new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, true);
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, androidtv, cast);
        wiring.enrollment().adopt(shieldAt("shield", "10.0.0.30"));
        wiring.enrollment().adopt(new Device("speaker", "Kitchen", DeviceKind.CAST, "10.0.0.40",
                Map.of("cast", Map.of("host", "10.0.0.40", "port", "8009")), Instant.EPOCH));
        List<Device> registered = wiring.registry().findAll();
        StubAdapter.StubHandle connected = androidtv.handles.get("shield");

        // Paired again or moved by an earlier proof while this one ran: no longer where it began.
        wiring.enrollment().onMoved(new DeviceMovedEvent("shield", "androidtv", "10.0.0.20", "10.0.0.50",
                Map.of("port", "6467"), PROVED_WITH_AA));
        // Paired again in place while this one ran, with another device's certificate.
        wiring.enrollment().onMoved(new DeviceMovedEvent("shield", "androidtv", "10.0.0.30", "10.0.0.50",
                Map.of("port", "6467"), Map.of("certificateFingerprint", "BB")));
        // Already where the proof says.
        wiring.enrollment().onMoved(new DeviceMovedEvent("shield", "androidtv", "10.0.0.30", "10.0.0.30",
                Map.of("port", "6467"), PROVED_WITH_AA));
        // Forgotten meanwhile.
        wiring.enrollment().onMoved(new DeviceMovedEvent("gone", "androidtv", "10.0.0.20", "10.0.0.50", Map.of(),
                PROVED_WITH_AA));
        // Without the connection that was proved.
        wiring.enrollment().onMoved(new DeviceMovedEvent("speaker", "androidtv", "10.0.0.40", "10.0.0.50",
                Map.of(), PROVED_WITH_AA));

        assertThat(wiring.registry().findAll()).containsExactlyInAnyOrderElementsOf(registered);
        assertThat(connected.closed).isFalse();
        assertThat(androidtv.handles).containsOnlyKeys("shield").containsValue(connected);
    }

    @Test
    void aDeviceRegisteredAtTheNewAddressDoesNotStopTheMove() {
        // Two devices that swapped addresses: the proof says the one registered there is not there any more.
        StubAdapter androidtv = new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, true);
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, androidtv, cast);
        wiring.enrollment().adopt(shieldAt("living", "10.0.0.20"));
        wiring.enrollment().adopt(shieldAt("bedroom", "10.0.0.30"));

        wiring.enrollment().onMoved(new DeviceMovedEvent("living", "androidtv", "10.0.0.20", "10.0.0.30",
                Map.of("port", "6466"), PROVED_WITH_AA));

        assertThat(wiring.registry().findAll()).extracting(Device::id, Device::host)
                .containsExactlyInAnyOrder(tuple("living", "10.0.0.30"), tuple("bedroom", "10.0.0.30"));
    }

    @Test
    void aProofAtTheAddressTheDevicesHostNameResolvesToMovesNothing() {
        StubAdapter androidtv = new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, true);
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        InetAddress shieldAddress = InetAddress.ofLiteral("10.0.0.20");
        Wiring wiring = wire(
                host -> host.equals("shield.lan") ? Optional.of(shieldAddress) : HostAddresses.lookup(host),
                androidtv, cast);
        Device named = shieldAt("shield", "shield.lan");
        wiring.enrollment().adopt(named);
        StubAdapter.StubHandle connected = androidtv.handles.get("shield");

        wiring.enrollment().onMoved(new DeviceMovedEvent("shield", "androidtv", "shield.lan", "10.0.0.20",
                Map.of("port", "6466"), PROVED_WITH_AA));

        assertThat(wiring.registry().findAll()).containsExactly(named);
        assertThat(connected.closed).isFalse();
    }

    /** A Cast receiver registered on its own; it is told apart by the {@code stableId} it announces. */
    private static Device receiver(String id, String stableId, String host) {
        return new Device(id, id, DeviceKind.CAST, host,
                Map.of("cast", Map.of("host", host, "port", "8009", "stableId", stableId)), Instant.EPOCH);
    }

    private static DeviceDiscoveredEvent announced(String name, String stableId, String host) {
        return new DeviceDiscoveredEvent(new DiscoveredDevice("cast", name, host, 8009, Map.of("id", stableId)));
    }

    /** Where the device's Cast connection dials. */
    private static String castHost(Wiring wiring, String id) {
        return wiring.registry().findById(id).orElseThrow().adapterSettings("cast").get("host");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void receiversThatTradedAddressesAreEachFollowedWhicheverAnnouncesItselfFirst(boolean kitchenFirst) {
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, cast);
        wiring.enrollment().adopt(receiver("kitchen", "X", "10.0.0.20"));
        wiring.enrollment().adopt(receiver("bedroom", "Y", "10.0.0.30"));
        StubAdapter.StubHandle kitchen = cast.handles.get("kitchen");
        StubAdapter.StubHandle bedroom = cast.handles.get("bedroom");
        List<DeviceDiscoveredEvent> announcements = List.of(
                announced("Kitchen", "X", "10.0.0.30"), announced("Bedroom", "Y", "10.0.0.20"));

        // Each once: discovery does not repeat an announcement that says nothing new.
        (kitchenFirst ? announcements : announcements.reversed()).forEach(wiring.enrollment()::onDiscovered);

        assertThat(castHost(wiring, "kitchen")).isEqualTo("10.0.0.30");
        assertThat(castHost(wiring, "bedroom")).isEqualTo("10.0.0.20");
        assertThat(List.of(kitchen, bedroom)).as("the connections to the old addresses")
                .allMatch(handle -> handle.closed);
    }

    @Test
    void aReceiverThatTookAnothersAddressIsFollowedAlsoWhenTheOtherIsRegisteredFirst() {
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, cast);
        wiring.enrollment().adopt(receiver("bedroom", "Y", "10.0.0.30"));
        wiring.enrollment().adopt(receiver("kitchen", "X", "10.0.0.20"));

        wiring.enrollment().onDiscovered(announced("Kitchen", "X", "10.0.0.30"));
        wiring.enrollment().onDiscovered(announced("Bedroom", "Y", "10.0.0.40"));

        assertThat(castHost(wiring, "kitchen")).isEqualTo("10.0.0.30");
        assertThat(castHost(wiring, "bedroom")).isEqualTo("10.0.0.40");
    }

    @Test
    void aReceiverWithANewIdAtItsOldAddressIsStillTheDeviceRegisteredThere() {
        // A Chromecast that was reset; it answers at another port, so its entry is seen to be brought up to date.
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, cast);
        wiring.enrollment().adopt(receiver("kitchen", "X", "10.0.0.20"));

        wiring.enrollment().onDiscovered(new DeviceDiscoveredEvent(
                new DiscoveredDevice("cast", "Kitchen", "10.0.0.20", 8010, Map.of("id", "Z"))));

        assertThat(wiring.registry().findById("kitchen").orElseThrow().adapterSettings("cast"))
                .isEqualTo(Map.of("host", "10.0.0.20", "port", "8010", "stableId", "Z"));
    }

    @Test
    void aDeviceThatIsOnlyAReceiverIsAtTheAddressTheReceiverMovedTo() {
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        StubAdapter upnp = new StubAdapter("upnp", DeviceKind.UPNP, true, false).dialingTheDeviceAddress();
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        Wiring wiring = wire(HostAddresses::lookup, cast, upnp, webos);
        wiring.enrollment().adopt(receiver("kitchen", "X", "10.0.0.20"));

        wiring.enrollment().onDiscovered(announced("Kitchen", "X", "10.0.0.99"));

        assertThat(wiring.registry().findAll()).containsExactly(receiver("kitchen", "X", "10.0.0.99"));

        // What has the old address now is another device, whether it announces itself or is paired there.
        wiring.enrollment().onDiscovered(new DeviceDiscoveredEvent(
                new DiscoveredDevice("upnp", "Office Speaker", "10.0.0.20", 1400, Map.of())));
        Device office = wiring.enrollment().attach("10.0.0.20", "Office TV", DeviceKind.WEBOS, "webos", _ -> Map.of());
        assertThat(office).extracting(Device::name, Device::host).containsExactly("Office TV", "10.0.0.20");
        assertThat(wiring.registry().findById("kitchen").orElseThrow().adapters()).containsOnlyKeys("cast");

        // The renderer in the same TV is where the receiver is.
        wiring.enrollment().onDiscovered(new DeviceDiscoveredEvent(
                new DiscoveredDevice("upnp", "Kitchen DLNA", "10.0.0.99", 1400, Map.of())));
        assertThat(wiring.registry().findById("kitchen").orElseThrow().adapters()).containsOnlyKeys("cast", "upnp");
    }

    @Test
    void aDeviceWithAnotherConnectionKeepsItsAddressWhenItsReceiverMoves() {
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, webos, cast);
        wiring.enrollment().adopt(device("tv", "webos", "10.0.0.20")
                .withAdapter("cast", Map.of("host", "10.0.0.20", "port", "8009", "stableId", "X")));

        wiring.enrollment().onDiscovered(announced("Living Room", "X", "10.0.0.99"));

        assertThat(wiring.registry().findById("tv").orElseThrow().host()).isEqualTo("10.0.0.20");
        assertThat(castHost(wiring, "tv")).isEqualTo("10.0.0.99");
    }

    /** Such as what is left of a TV paired by its name once its other connection was split off. */
    @Test
    void aDeviceRegisteredByHostNameKeepsTheNameWhereverItsReceiverIs() {
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, cast);
        wiring.enrollment().adopt(new Device("tv", "tv", DeviceKind.CAST, "tv.lan",
                receiver("tv", "X", "10.0.0.20").adapters(), Instant.EPOCH));

        wiring.enrollment().onDiscovered(announced("Living Room", "X", "10.0.0.20"));
        assertThat(wiring.registry().findById("tv").orElseThrow().host()).isEqualTo("tv.lan");

        wiring.enrollment().onDiscovered(announced("Living Room", "X", "10.0.0.99"));
        assertThat(wiring.registry().findById("tv").orElseThrow().host()).isEqualTo("tv.lan");
        assertThat(castHost(wiring, "tv")).isEqualTo("10.0.0.99");
    }

    @Test
    void anAddressTheReceiverLeftEarlierIsCorrectedWithoutAReconnect() {
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, cast);
        // As saved by a version that followed only the receiver.
        wiring.enrollment().adopt(new Device("kitchen", "kitchen", DeviceKind.CAST, "10.0.0.20",
                receiver("kitchen", "X", "10.0.0.99").adapters(), Instant.EPOCH));
        StubAdapter.StubHandle connected = cast.handles.get("kitchen");

        wiring.enrollment().onDiscovered(announced("Kitchen", "X", "10.0.0.99"));

        assertThat(wiring.registry().findAll()).containsExactly(receiver("kitchen", "X", "10.0.0.99"));
        assertThat(cast.handles).containsValue(connected);
        assertThat(connected.closed).isFalse();
    }

    @Test
    void addingAReceiverWhoseNameBelongsToTwoDevicesRegistersANewOne() {
        StubAdapter androidtv = new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, false);
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, androidtv, cast);
        wiring.registry().save(new Device("a", "Living Room", DeviceKind.ANDROID_TV, "10.0.0.6",
                Map.of("androidtv", Map.of()), Instant.EPOCH));
        wiring.registry().save(new Device("b", "Living Room", DeviceKind.CAST, "10.0.0.7",
                Map.of("cast", Map.of("host", "10.0.0.7", "port", "8009")), Instant.EPOCH));
        cast.visible.add(new DiscoveredDevice("cast", "Living Room", "10.0.0.9", 8009, Map.of()));

        Device added = wiring.enrollment().addDiscovered("cast", "10.0.0.9", 8009);

        assertThat(added.id()).isNotIn("a", "b");
        assertThat(wiring.registry().findById("a").orElseThrow().hasAdapter("cast")).isFalse();
    }

    @Test
    void aReceiverThatDialsTheDeviceAddressNeverJoinsADeviceByNameAlone() {
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        StubAdapter sonos = new StubAdapter("sonos", DeviceKind.SONOS, true, false).dialingTheDeviceAddress();
        Wiring wiring = wire(HostAddresses::lookup, webos, sonos);
        wiring.registry().save(new Device("tv", "Living Room", DeviceKind.WEBOS, "10.0.0.6",
                Map.of("webos", Map.of()), Instant.EPOCH));
        DiscoveredDevice room = new DiscoveredDevice("sonos", "Living Room", "10.0.0.9", 1400, Map.of());
        sonos.visible.add(room);

        wiring.enrollment().onDiscovered(new DeviceDiscoveredEvent(room));
        assertThat(wiring.registry().findById("tv").orElseThrow().hasAdapter("sonos")).isFalse();
        assertThat(wiring.enrollment().addable()).containsExactly(room);

        Device added = wiring.enrollment().addDiscovered("sonos", "10.0.0.9", 1400);
        assertThat(added.id()).isNotEqualTo("tv");
        assertThat(added.host()).isEqualTo("10.0.0.9");

        wiring.registry().delete(added.id());
        wiring.enrollment().adopt(wiring.registry().findById("tv").orElseThrow());
        assertThat(wiring.registry().findById("tv").orElseThrow().hasAdapter("sonos")).isFalse();
    }

    @Test
    void aReceiverThatDialsTheDeviceAddressJoinsTheDeviceAtThatAddress() {
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        StubAdapter upnp = new StubAdapter("upnp", DeviceKind.UPNP, true, false).dialingTheDeviceAddress();
        Wiring wiring = wire(HostAddresses::lookup, webos, upnp);
        wiring.registry().save(new Device("tv", "Living Room TV", DeviceKind.WEBOS, "10.0.0.9",
                Map.of("webos", Map.of()), Instant.EPOCH));
        DiscoveredDevice renderer = new DiscoveredDevice("upnp", "[TV] Renderer", "10.0.0.9", 1400, Map.of());
        upnp.visible.add(renderer);

        wiring.enrollment().onDiscovered(new DeviceDiscoveredEvent(renderer));

        assertThat(wiring.registry().findById("tv").orElseThrow().hasAdapter("upnp")).isTrue();
    }

    @Test
    void mergeMovesAnEntryThatDialsTheDeviceAddressOnlyToADeviceAtThatAddress() {
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        StubAdapter sonos = new StubAdapter("sonos", DeviceKind.SONOS, true, false).dialingTheDeviceAddress();
        InetAddress tvAddress = InetAddress.ofLiteral("10.0.0.9");
        Wiring wiring = wire(host -> host.equals("tv.local") ? Optional.of(tvAddress) : HostAddresses.lookup(host),
                webos, sonos);
        wiring.registry().save(new Device("tv", "Living Room", DeviceKind.WEBOS, "10.0.0.6",
                Map.of("webos", Map.of()), Instant.EPOCH));
        wiring.registry().save(new Device("named", "Living Room", DeviceKind.WEBOS, "tv.local",
                Map.of("webos", Map.of()), Instant.EPOCH));
        wiring.enrollment().adopt(new Device("speaker", "Living Room", DeviceKind.SONOS, "10.0.0.9",
                Map.of("sonos", Map.of("port", "1400")), Instant.EPOCH));
        Enrollment enrollment = wiring.enrollment();

        assertThatThrownBy(() -> enrollment.merge("tv", "speaker"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The sonos connection of Living Room only works at 10.0.0.9, and Living Room is at 10.0.0.6");
        assertThat(wiring.registry().findById("speaker")).isPresent();

        assertThat(enrollment.merge("named", "speaker").adapters()).containsOnlyKeys("webos", "sonos");
        assertThat(wiring.registry().findById("speaker")).isEmpty();
    }

    @Test
    void addingThroughAModuleThatIsSwitchedOffIsRefused() {
        Enrollment enrollment = wire(HostAddresses::lookup,
                new StubAdapter("androidtv", DeviceKind.ANDROID_TV, false, false)).enrollment();

        assertThatThrownBy(() -> enrollment.addDiscovered("cast", "10.0.0.9", 8009))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The cast module is switched off");
    }

    @Test
    void addingAReceiverThatIsNoLongerVisibleIsRefused() {
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, cast);
        cast.visible.add(new DiscoveredDevice("cast", "Kitchen", "10.0.0.9", 8009, Map.of()));
        Enrollment enrollment = wiring.enrollment();

        assertThatThrownBy(() -> enrollment.addDiscovered("cast", "10.0.0.9", 8010))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("That device is no longer visible on the network");
        assertThat(wiring.registry().findAll()).isEmpty();
    }

    @Test
    void aDeviceThatMustBePairedCannotBeAddedOrAddedTwice() {
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, true);
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, webos, cast);
        webos.visible.add(new DiscoveredDevice("webos", "LG TV", "10.0.0.8", 3000, Map.of()));
        cast.visible.add(new DiscoveredDevice("cast", "Kitchen", "10.0.0.9", 8009, Map.of()));
        Enrollment enrollment = wiring.enrollment();

        assertThatThrownBy(() -> enrollment.addDiscovered("webos", "10.0.0.8", 3000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("LG TV has to be paired, not added");
        enrollment.addDiscovered("cast", "10.0.0.9", 8009);
        assertThatThrownBy(() -> enrollment.addDiscovered("cast", "10.0.0.9", 8009))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Kitchen is already added");
    }

    @Test
    void mergingAConnectionTheTargetAlreadyHasIsRefused() {
        Wiring wiring = wire(HostAddresses::lookup, new StubAdapter("cast", DeviceKind.CAST, true, false));
        wiring.enrollment().adopt(device("kitchen", "cast", "10.0.0.9"));
        wiring.enrollment().adopt(device("hall", "cast", "10.0.0.10"));
        Enrollment enrollment = wiring.enrollment();

        assertThatThrownBy(() -> enrollment.merge("kitchen", "hall"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("kitchen already has a cast connection");
        assertThatThrownBy(() -> enrollment.merge("kitchen", "kitchen"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Pick two different devices to merge");
        assertThat(wiring.registry().findAll()).hasSize(2);
    }

    @Test
    void splittingAConnectionTheDeviceLacksOrItsOnlyOneIsRefused() {
        Enrollment enrollment = wire(HostAddresses::lookup, new StubAdapter("cast", DeviceKind.CAST, true, false))
                .enrollment();
        enrollment.adopt(device("kitchen", "cast", "10.0.0.9"));

        assertThatThrownBy(() -> enrollment.split("kitchen", "upnp"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("kitchen has no DLNA/UPnP connection");
        assertThatThrownBy(() -> enrollment.split("kitchen", "cast"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("kitchen has only one connection; there is nothing to split");
    }

    @Test
    void anAnnouncedDeviceThatMustBePairedIsNotMergedAutomatically() {
        StubAdapter webos = new StubAdapter("webos", DeviceKind.WEBOS, false, true);
        Wiring wiring = wire(HostAddresses::lookup, webos);
        wiring.enrollment().adopt(device("tv", "webos", "10.0.0.8"));

        wiring.enrollment().onDiscovered(new DeviceDiscoveredEvent(
                new DiscoveredDevice("webos", "LG TV", "10.0.0.8", 3000, Map.of())));
        wiring.enrollment().onDiscovered(new DeviceDiscoveredEvent(
                new DiscoveredDevice("cast", "Kitchen", "10.0.0.9", 8009, Map.of())));

        assertThat(wiring.registry().findAll()).extracting(Device::id).containsExactly("tv");
    }

    /** One adapter's discovery failing must not take the setup page and every pairing down with it. */
    @Test
    void anAdapterWhoseDiscoveryFailsHidesOnlyItsOwnDevices() {
        StubAdapter broken = new StubAdapter("webos", DeviceKind.WEBOS, false, true) {
            @Override
            public List<DiscoveredDevice> discovered() {
                throw new IllegalArgumentException("URLDecoder: Illegal hex characters in escape (%) pattern");
            }
        };
        StubAdapter cast = new StubAdapter("cast", DeviceKind.CAST, true, false);
        Wiring wiring = wire(HostAddresses::lookup, broken, cast);
        DiscoveredDevice receiver = new DiscoveredDevice("cast", "Kitchen", "10.0.0.9", 8009, Map.of());
        cast.visible.add(receiver);

        assertThat(wiring.enrollment().discovered()).containsExactly(receiver);
        assertThat(wiring.enrollment().addable()).containsExactly(receiver);
        assertThat(wiring.enrollment().pairable()).isEmpty();
        assertThat(wiring.enrollment().attach("10.0.0.20", "Bedroom TV", DeviceKind.WEBOS, "webos", _ -> Map.of()).host())
                .isEqualTo("10.0.0.20");
    }

    @Test
    void anAdapterWithoutDiscoveryAddsNothingAndStillConnects() {
        DeviceAdapter plain = new DeviceAdapter() {
            @Override
            public String id() {
                return "plain";
            }

            @Override
            public DeviceKind kind() {
                return DeviceKind.ANDROID_TV;
            }

            @Override
            public Set<Capability> capabilities(Device device) {
                return Set.of();
            }

            @Override
            public DeviceHandle connect(Device device, Consumer<DeviceState> onChange) {
                return new StubAdapter.StubHandle(onChange);
            }
        };
        Wiring wiring = wire(HostAddresses::lookup, plain);

        wiring.enrollment().adopt(device("a", "plain", "10.0.0.5"));

        assertThat(wiring.enrollment().discovered()).isEmpty();
        assertThat(wiring.enrollment().addable()).isEmpty();
        assertThat(wiring.connections().handles("a")).containsKey("plain");
    }

    @Test
    void aForgetRacingAConnectLeavesNoHandle() throws Exception {
        BlockingAdapter slow = new BlockingAdapter("slow", "a");
        Wiring wiring = wire(HostAddresses::lookup, slow);
        Future<?> adopting = background.submit(() -> wiring.enrollment().adopt(device("a", "slow", "10.0.0.5")));
        assertThat(slow.entered.await(5, TimeUnit.SECONDS)).isTrue();

        wiring.enrollment().forget("a");
        slow.release();
        adopting.get(5, TimeUnit.SECONDS);

        assertThat(wiring.registry().findById("a")).isEmpty();
        assertThat(wiring.connections().handles("a")).isEmpty();
        assertThat(slow.handles.get("a").closed).isTrue();
    }

    @Test
    void whatASupersededSessionLearnsWhileItsSuccessorCommitsIsNotWritten() throws Exception {
        List<LearnedSettings> sinks = new CopyOnWriteArrayList<>();
        StubAdapter tv = new StubAdapter("tv", DeviceKind.ANDROID_TV, false, false) {
            @Override
            public DeviceHandle connect(Device device, Consumer<DeviceState> onChange, LearnedSettings learned) {
                sinks.add(learned);
                return connect(device, onChange);
            }
        };
        Wiring wiring = wire(HostAddresses::lookup, tv);
        Device device = device("a", "tv", "10.0.0.5");
        wiring.enrollment().adopt(device);

        Thread stale;
        synchronized (wiring.lock()) {
            stale = Thread.ofPlatform().start(() -> sinks.getFirst().store(Map.of("clientKey", "stale")));
            await().until(() -> stale.getState() == Thread.State.BLOCKED);
            wiring.connections().begin(device);
        }
        stale.join(5_000);

        assertThat(wiring.registry().findById("a").orElseThrow().adapterSettings("tv")).doesNotContainKey("clientKey");
    }

    @Test
    void forgettingAnUnknownDeviceChangesNothing() {
        StubAdapter stub = new StubAdapter("stub", DeviceKind.ANDROID_TV, false, false);
        FullDisk disk = new FullDisk(new JsonFileDeviceRegistry(dir.resolve("devices.json")));
        Wiring wiring = wire(disk, HostAddresses::lookup, stub);
        wiring.enrollment().adopt(device("tv", "stub", "10.0.0.5"));
        published.clear();
        disk.roomFor(0); // a write would throw

        wiring.enrollment().forget("unknown");

        assertThat(wiring.registry().findAll()).extracting(Device::id).containsExactly("tv");
        assertThat(stub.forgotten).isEmpty();
        assertThat(wiring.connections().handles("tv")).containsValue(stub.handles.get("tv"));
        assertThat(stub.handles.get("tv").closed).isFalse();
        assertThat(published).isEmpty();
    }

    @Test
    void onlyAForgetSaysOnceThatTheDeviceIsForgottenAfterItsConnectionsClosed() {
        StubAdapter one = new StubAdapter("one", DeviceKind.ANDROID_TV, false, false);
        StubAdapter two = new StubAdapter("two", DeviceKind.CAST, false, false);
        Wiring wiring = wire(HostAddresses::lookup, one, two);
        wiring.enrollment().adopt(device("a", "one", "10.0.0.5"));
        wiring.enrollment().adopt(device("b", "two", "10.0.0.6"));
        published.clear();

        wiring.enrollment().merge("a", "b");
        Device split = wiring.enrollment().split("a", "two");
        assertThat(published).as("a merge and a split forget nothing")
                .noneMatch(DeviceForgottenEvent.class::isInstance);
        List<Boolean> closedWhenForgotten = new CopyOnWriteArrayList<>();
        onPublish = event -> {
            if (event instanceof DeviceForgottenEvent(String id)) {
                closedWhenForgotten.add(two.handles.get(id).closed);
            }
        };

        wiring.enrollment().forget(split.id());

        assertThat(published).filteredOn(DeviceForgottenEvent.class::isInstance)
                .containsExactly(new DeviceForgottenEvent(split.id()));
        assertThat(published.getLast()).isEqualTo(new DeviceForgottenEvent(split.id()));
        assertThat(closedWhenForgotten).as("the connection was closed when the event was published")
                .containsExactly(true);
    }

    @Test
    void aForgetThatFailsLeavesTheDeviceConnected() {
        StubAdapter stub = new StubAdapter("stub", DeviceKind.ANDROID_TV, false, false) {
            @Override
            public void forget(Device device) {
                throw new IllegalStateException("secrets.json is read-only");
            }
        };
        Wiring wiring = wire(HostAddresses::lookup, stub);
        wiring.enrollment().adopt(device("tv", "stub", "10.0.0.5"));

        published.clear();

        assertThatThrownBy(() -> wiring.enrollment().forget("tv")).hasMessageContaining("read-only");

        assertThat(published).noneMatch(DeviceForgottenEvent.class::isInstance);
        assertThat(wiring.registry().findById("tv")).isPresent();
        assertThat(wiring.connections().handles("tv")).containsValue(stub.handles.get("tv"));
        assertThat(stub.handles.get("tv").closed).isFalse();
        assertThat(stub.finished).isEmpty();
    }

    @Test
    void aKeyThatCannotBeRemovedLeavesTheDeviceRegisteredAndConnected() {
        StubAdapter stub = new StubAdapter("stub", DeviceKind.WEBOS, false, false);
        StoredPairingKeys readOnly = new StoredPairingKeys() {
            @Override
            public void forget(Device device, List<Device> registered) {
                throw new IllegalStateException("secrets.json is read-only");
            }
        };
        Wiring wiring = wire(readOnly, HostAddresses::lookup, stub);
        wiring.enrollment().adopt(device("tv", "stub", "10.0.0.5"));
        published.clear();

        assertThatThrownBy(() -> wiring.enrollment().forget("tv")).hasMessageContaining("read-only");

        assertThat(wiring.registry().findById("tv")).isPresent();
        assertThat(wiring.connections().handles("tv")).containsValue(stub.handles.get("tv"));
        assertThat(stub.handles.get("tv").closed).isFalse();
        assertThat(published).isEmpty();
    }

    @Test
    void theKeysOfADeviceMoveAtStartupWhateverModuleIsOn() {
        StoredPairingKeys moving = new StoredPairingKeys() {
            @Override
            public Device migrate(Device device) {
                return device.withAdapter("webos", Map.of("keyRef", "moved"));
            }
        };
        Wiring wiring = wire(moving, HostAddresses::lookup);
        wiring.registry().save(device("tv", "webos", "10.0.0.5"));

        wiring.enrollment().start();

        assertThat(new JsonFileDeviceRegistry(dir.resolve("devices.json")).findById("tv").orElseThrow()
                .adapterSettings("webos")).containsEntry("keyRef", "moved");
    }

    @Test
    void theKeysNoEntryNamesAreRemovedAtStartupUnderTheLockBeforeAnythingConnects() {
        record Sweep(List<Device> registered, boolean underTheLock, boolean beforeAnyConnect) {
        }
        StubAdapter tv = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        AtomicReference<RegistryLock> lock = new AtomicReference<>();
        List<Sweep> sweeps = new CopyOnWriteArrayList<>();
        StoredPairingKeys sweeping = new StoredPairingKeys() {
            @Override
            public Device migrate(Device device) {
                return device.withAdapter("webos", Map.of("keyRef", "moved"));
            }

            @Override
            public void removeUnnamed(List<Device> registered) {
                sweeps.add(new Sweep(registered, Thread.holdsLock(lock.get()), tv.handles.isEmpty()));
            }
        };
        Wiring wiring = wire(sweeping, HostAddresses::lookup, tv);
        lock.set(wiring.lock());
        wiring.registry().save(device("tv", "webos", "10.0.0.5"));

        wiring.enrollment().start();

        Device migrated = device("tv", "webos", "10.0.0.5").withAdapter("webos", Map.of("keyRef", "moved"));
        assertThat(sweeps).containsExactly(new Sweep(List.of(migrated), true, true));
        assertThat(tv.handles).containsKey("tv");
    }

    @Test
    void aStartupThatCannotRemoveUnnamedKeysStillConnectsTheDevices() {
        StubAdapter tv = new StubAdapter("webos", DeviceKind.WEBOS, false, false);
        StoredPairingKeys readOnly = new StoredPairingKeys() {
            @Override
            public void removeUnnamed(List<Device> registered) {
                throw new StorageException("No space left on device");
            }
        };
        Wiring wiring = wire(readOnly, HostAddresses::lookup, tv);
        wiring.registry().save(device("tv", "webos", "10.0.0.5"));

        wiring.enrollment().start();

        assertThat(tv.handles).containsKey("tv");
    }

    @Test
    void anAdapterFinishesForgettingOutsideTheLock() throws Exception {
        CountDownLatch finishing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        StubAdapter speaker = new StubAdapter("bluetooth", DeviceKind.BLUETOOTH, false, false) {
            @Override
            public void afterForget(Device device) {
                finishing.countDown();
                try {
                    release.await();
                } catch (InterruptedException _) {
                    Thread.currentThread().interrupt();
                }
                super.afterForget(device);
            }
        };
        StubAdapter tv = new StubAdapter("tv", DeviceKind.ANDROID_TV, false, false);
        Wiring wiring = wire(HostAddresses::lookup, speaker, tv);
        wiring.enrollment().adopt(device("jbl", "bluetooth", "AA:BB:CC:DD:EE:FF"));
        Future<?> forgetting = background.submit(() -> wiring.enrollment().forget("jbl"));
        assertThat(finishing.await(5, TimeUnit.SECONDS)).isTrue();

        background.submit(() -> wiring.enrollment().adopt(device("tv", "tv", "10.0.0.5"))).get(5, TimeUnit.SECONDS);

        assertThat(wiring.registry().findAll()).extracting(Device::id).containsExactly("tv");
        assertThat(speaker.handles.get("jbl").closed).isTrue();
        assertThat(published).contains(new DeviceForgottenEvent("jbl")).anySatisfy(event -> assertThat(event)
                .isInstanceOfSatisfying(DeviceStateChangedEvent.class, changed -> assertThat(changed)
                        .returns("jbl", DeviceStateChangedEvent::deviceId)
                        .returns(DeviceStatus.DISCONNECTED, gone -> gone.state().status())));
        assertThat(speaker.finished).isEmpty();
        release.countDown();
        forgetting.get(5, TimeUnit.SECONDS);
        assertThat(speaker.finished).containsExactly("jbl");
    }

    @Test
    void anAdapterThatFailsToFinishForgettingLeavesTheDeviceForgotten() {
        StubAdapter speaker = new StubAdapter("bluetooth", DeviceKind.BLUETOOTH, false, false) {
            @Override
            public void afterForget(Device device) {
                throw new IllegalStateException("bluetoothd did not answer");
            }
        };
        Wiring wiring = wire(HostAddresses::lookup, speaker);
        wiring.enrollment().adopt(device("jbl", "bluetooth", "AA:BB:CC:DD:EE:FF"));

        wiring.enrollment().forget("jbl");

        assertThat(wiring.registry().findAll()).isEmpty();
        assertThat(wiring.connections().handles("jbl")).isEmpty();
        assertThat(published).contains(new DeviceForgottenEvent("jbl"));
    }

    @Test
    void aMergeThatCannotBeSavedLeavesTheSourceConnected() {
        StubAdapter one = new StubAdapter("one", DeviceKind.ANDROID_TV, false, false);
        StubAdapter two = new StubAdapter("two", DeviceKind.CAST, false, false);
        FullDisk disk = new FullDisk(new JsonFileDeviceRegistry(dir.resolve("devices.json")));
        Wiring wiring = wire(disk, HostAddresses::lookup, one, two);
        wiring.enrollment().adopt(device("a", "one", "10.0.0.5"));
        wiring.enrollment().adopt(device("b", "two", "10.0.0.6"));
        disk.roomFor(0);

        assertThatThrownBy(() -> wiring.enrollment().merge("a", "b")).hasMessageContaining("No space");

        assertThat(wiring.registry().findAll())
                .containsExactly(device("a", "one", "10.0.0.5"), device("b", "two", "10.0.0.6"));
        assertThat(wiring.connections().handles("b")).containsValue(two.handles.get("b"));
        assertThat(two.handles.get("b").closed).isFalse();
    }

    @Test
    void aSplitThatCannotBeSavedLeavesTheDeviceWhole() {
        StubAdapter one = new StubAdapter("one", DeviceKind.ANDROID_TV, false, false);
        StubAdapter two = new StubAdapter("two", DeviceKind.CAST, false, false);
        FullDisk disk = new FullDisk(new JsonFileDeviceRegistry(dir.resolve("devices.json")));
        Wiring wiring = wire(disk, HostAddresses::lookup, one, two);
        Device tv = device("tv", "one", "10.0.0.5").withAdapter("two", Map.of("host", "10.0.0.9"));
        wiring.enrollment().adopt(tv);
        disk.roomFor(0);

        assertThatThrownBy(() -> wiring.enrollment().split("tv", "two")).hasMessageContaining("No space");

        assertThat(wiring.registry().findAll()).containsExactly(tv);
        assertThat(wiring.connections().handles("tv"))
                .containsExactly(Map.entry("one", one.handles.get("tv")), Map.entry("two", two.handles.get("tv")));
        assertThat(List.of(one.handles.get("tv"), two.handles.get("tv"))).noneMatch(handle -> handle.closed);
    }

    @Test
    void aMergeOnADiskWithRoomForOneWriteLosesNoDevice() {
        StubAdapter one = new StubAdapter("one", DeviceKind.ANDROID_TV, false, false);
        StubAdapter two = new StubAdapter("two", DeviceKind.CAST, false, false);
        FullDisk disk = new FullDisk(new JsonFileDeviceRegistry(dir.resolve("devices.json")));
        Wiring wiring = wire(disk, HostAddresses::lookup, one, two);
        wiring.enrollment().adopt(device("a", "one", "10.0.0.5"));
        wiring.enrollment().adopt(device("b", "two", "10.0.0.6"));
        disk.roomFor(1);

        wiring.enrollment().merge("a", "b");

        assertThat(new JsonFileDeviceRegistry(dir.resolve("devices.json")).findAll())
                .containsExactly(device("a", "one", "10.0.0.5").withAdapter("two", Map.of()));
    }

    @Test
    void aSplitOnADiskWithRoomForOneWriteLosesNoConnection() {
        StubAdapter one = new StubAdapter("one", DeviceKind.ANDROID_TV, false, false);
        StubAdapter two = new StubAdapter("two", DeviceKind.CAST, false, false);
        FullDisk disk = new FullDisk(new JsonFileDeviceRegistry(dir.resolve("devices.json")));
        Wiring wiring = wire(disk, HostAddresses::lookup, one, two);
        wiring.enrollment().adopt(device("tv", "one", "10.0.0.5").withAdapter("two", Map.of("host", "10.0.0.9")));
        disk.roomFor(1);

        Device split = wiring.enrollment().split("tv", "two");

        assertThat(new JsonFileDeviceRegistry(dir.resolve("devices.json")).findAll())
                .containsExactly(device("tv", "one", "10.0.0.5"), split);
        assertThat(split.adapters()).isEqualTo(Map.of("two", Map.of("host", "10.0.0.9")));
    }

    @Test
    void aHandleThatFailsToCloseStopsNoOtherStepOfAMerge() {
        StubAdapter one = new StubAdapter("one", DeviceKind.ANDROID_TV, false, false);
        StubAdapter two = new StubAdapter("two", DeviceKind.CAST, false, false);
        Wiring wiring = wire(HostAddresses::lookup, one, two);
        wiring.enrollment().adopt(device("a", "one", "10.0.0.5"));
        wiring.enrollment().adopt(device("b", "two", "10.0.0.6"));
        two.handles.get("b").closeFailure = new IllegalStateException("socket already gone");

        wiring.enrollment().merge("a", "b");

        assertThat(wiring.connections().handles("a")).containsOnlyKeys("one", "two");
        assertThat(wiring.connections().state("a").status()).isEqualTo(DeviceStatus.CONNECTED);
        assertThat(published).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(
                DeviceStateChangedEvent.class, e -> {
                    assertThat(e.deviceId()).isEqualTo("b");
                    assertThat(e.state().status()).isEqualTo(DeviceStatus.DISCONNECTED);
                }));
    }
}
