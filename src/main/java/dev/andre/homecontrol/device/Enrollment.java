package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.AdapterDiscovery;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceAdapter;
import dev.andre.homecontrol.core.DeviceDiscoveredEvent;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceMovedEvent;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.core.StoredPairingKeys;
import org.springframework.context.ApplicationEventPublisher;

import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * The only place devices are added, merged, split or forgotten. Every operation runs in three phases:
 * <ol>
 *   <li>before the {@link RegistryLock}, whatever may wait on the network or on other code: the adapters' discovered
 *       lists and, for {@link #attach}, resolving hosts;</li>
 *   <li>under it, the decision and the registry writes, the adapters' local {@code forget}/{@code migrate}, the
 *       pairing keys' ({@link StoredPairingKeys}, whatever module is on), what a pairing stores under the id it
 *       lands on ({@link #adoptPaired}) or the reference of the entry it attaches to ({@link #attach}), and
 *       {@link DeviceConnections#begin}/{@link DeviceConnections#end}, so connects follow the registry's order;</li>
 *   <li>after it, closing handles, completing connects, publishing events and, last, the adapters' work outside the
 *       process for a forgotten device ({@link DeviceAdapter#afterForget}).</li>
 * </ol>
 * {@link RegistryWork} runs the last two phases of each. Enrollment adopts, attaches, adds and forgets devices
 * itself, with {@link Discoveries} to judge what the adapters see, and shares its {@link RegistryWork} with the
 * collaborators that do the rest: {@link MergeAndSplit} merges and splits devices as the setup page asks,
 * {@link NetworkChanges} follows what discovery announces and adapters prove, and {@link RegistryStartup} brings the
 * registered devices up.
 */
final class Enrollment implements DeviceEnrollment {

    private static final String NOT_VISIBLE = "That device is no longer visible on the network";

    private final DeviceRegistry registry;
    private final Map<String, DeviceAdapter> adapters;
    private final StoredPairingKeys pairingKeys;
    private final Function<String, Optional<InetAddress>> resolver;
    private final RegistryWork work;
    private final Discoveries discoveries;
    private final RegistryStartup startup;
    private final MergeAndSplit mergeAndSplit;
    private final NetworkChanges networkChanges;

    Enrollment(DeviceRegistry registry, Map<String, DeviceAdapter> adapters, StoredPairingKeys pairingKeys,
               DeviceConnections connections, RegistryLock lock, ApplicationEventPublisher events,
               Function<String, Optional<InetAddress>> resolver) {
        this.registry = registry;
        this.adapters = adapters;
        this.pairingKeys = pairingKeys;
        this.resolver = resolver;
        this.work = new RegistryWork(lock, connections, events);
        this.discoveries = new Discoveries(adapters.values());
        this.startup = new RegistryStartup(registry, adapters, pairingKeys, work);
        this.mergeAndSplit = new MergeAndSplit(registry, adapters, discoveries, work, resolver);
        this.networkChanges = new NetworkChanges(registry, discoveries, work, resolver);
    }

    /** Checks, migrates and connects every registered device; see {@link RegistryStartup#start}. */
    void start() {
        startup.start();
    }

    /**
     * Registers a freshly paired device and brings it up. Adapters the registry already has for
     * this id (a Cast entry on a re-paired Shield) are kept, and pairing-free receivers seen at
     * the same address or under the same name are merged in.
     */
    @Override
    public void adopt(Device device) {
        List<DiscoveredDevice> visible = discovered();
        work.run(after -> adoptLocked(device, visible, after));
    }

    /**
     * Registers the device {@code pairing} makes from the registered devices under the registry lock, then as
     * {@link #adopt}: what the pairing stores under the id it picks, it stores under the lock as well.
     */
    @Override
    public Device adoptPaired(Function<List<Device>, Device> pairing) {
        List<DiscoveredDevice> visible = discovered();
        return work.call(after -> adoptLocked(pairing.apply(registry.findAll()), visible, after));
    }

    /** Under the registry lock; returns the device as saved. */
    private Device adoptLocked(Device device, List<DiscoveredDevice> visible, AfterLock after) {
        Device adopted = registry.findById(device.id())
                .map(existing -> DeviceMatching.keepOtherAdapters(existing, device))
                .orElse(device);
        adopted = discoveries.absorbAddable(adopted, visible, registry.findAll());
        registry.save(adopted);
        after.connect(adopted);
        return adopted;
    }

    @Override
    public void forget(String id) {
        work.run(after -> forgetLocked(id, after));
    }

    /** Under the registry lock. */
    private void forgetLocked(String id, AfterLock after) {
        Optional<Device> registered = registry.findById(id);
        if (registered.isEmpty()) {
            return;
        }
        Device device = registered.get();
        // Whatever module is on: a switched-off device's key leaves with it. Before the delete, so a key that
        // cannot be removed leaves the device registered.
        pairingKeys.forget(device, registry.findAll());
        device.adapters().keySet().forEach(adapterId -> {
            DeviceAdapter adapter = adapters.get(adapterId);
            if (adapter != null) {
                adapter.forget(device);
                after.finishForgetting(adapter, device);
            }
        });
        registry.delete(id);
        // Last, so a forget or delete that fails leaves the device registered and still connected.
        after.forget(id);
    }

    /**
     * For prompt-paired adapters (webOS, Tizen, Mac): adds {@code adapterId} with the settings {@code pairing} makes
     * to the registered device at {@code host}, or registers a new device there, and (re)connects it. {@code pairing}
     * runs under the lock, on the settings that device already has for the adapter, so a key it stores is saved with
     * the entry that names it. Goes through {@link #adopt}, so pairing-free receivers at that address are absorbed as
     * well. Host names are resolved before the lock; one registered meanwhile is compared by name.
     */
    @Override
    public Device attach(String host, String name, DeviceKind kind, String adapterId,
                         UnaryOperator<Map<String, String>> pairing) {
        List<Device> snapshot = registry.findAll();
        HostAddresses addresses = HostAddresses.resolve(
                Stream.concat(Stream.of(host), snapshot.stream().map(Device::host)).toList(), resolver);
        List<DiscoveredDevice> visible = discovered();
        return work.call(after -> {
            List<Device> registered = registry.findAll();
            Map<String, String> current = DeviceMatching.attachedTo(registered, host, addresses::same)
                    .map(device -> device.adapterSettings(adapterId))
                    .orElse(Map.of());
            Device merged = DeviceMatching.attach(registered, host, name, kind, adapterId, pairing.apply(current),
                    Instant.now(), addresses::same);
            return adoptLocked(merged, visible, after);
        });
    }

    /** What every adapter found; see {@link Discoveries#discovered}. */
    List<DiscoveredDevice> discovered() {
        return discoveries.discovered();
    }

    /** Discovered devices that need the pairing flow. */
    @Override
    public List<DiscoveredDevice> pairable() {
        return discoveries.pairable();
    }

    /** Pairing-free devices on the network that no registered device carries yet. */
    @Override
    public List<DiscoveredDevice> addable() {
        return discoveries.addable(discovered(), registry.findAll());
    }

    /** The setup page's "Add": merge into the matching device, or register a new one. */
    @Override
    public Device addDiscovered(String adapterId, String host, int port) {
        DeviceAdapter adapter = adapters.get(adapterId);
        if (adapter == null) {
            throw new IllegalArgumentException("The " + adapterId + " module is switched off");
        }
        AdapterDiscovery discovery = discoveries.discovery(adapterId)
                .orElseThrow(() -> new IllegalArgumentException(NOT_VISIBLE));
        DiscoveredDevice found = discovery.discovered().stream()
                .filter(candidate -> candidate.host().equalsIgnoreCase(host) && candidate.port() == port)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(NOT_VISIBLE));
        Map<String, String> settings = discovery.settingsFor(found)
                .orElseThrow(() -> new IllegalArgumentException(found.name() + " has to be paired, not added"));
        return work.call(after -> {
            List<Device> registered = registry.findAll();
            if (discoveries.isRegistered(registered, found)) {
                throw new IllegalArgumentException(found.name() + " is already added");
            }
            Device device = DeviceMatching.owner(registered, found, discovery.remembersOwnHost())
                    .map(target -> target.withAdapter(adapterId, settings))
                    .orElseGet(() -> new Device(DeviceMatching.uniqueId(registered, adapterId, found.host()),
                            found.name(), adapter.kind(), found.host(), Map.of(adapterId, settings), Instant.now()));
            registry.save(device);
            after.connect(device);
            return device;
        });
    }

    /** The automatic merge of what discovery announces; see {@link NetworkChanges#onDiscovered}. */
    void onDiscovered(DeviceDiscoveredEvent event) {
        networkChanges.onDiscovered(event);
    }

    /** A device an adapter proved at a new address is moved there; see {@link NetworkChanges#onMoved}. */
    void onMoved(DeviceMovedEvent event) {
        networkChanges.onMoved(event);
    }

    /** See {@link MergeAndSplit#merge}. */
    @Override
    public Device merge(String targetId, String sourceId) {
        return mergeAndSplit.merge(targetId, sourceId);
    }

    /** See {@link MergeAndSplit#split}. */
    @Override
    public Device split(String id, String adapterId) {
        return mergeAndSplit.split(id, adapterId);
    }
}
