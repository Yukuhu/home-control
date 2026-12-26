package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.AdapterDiscovery;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceDiscoveredEvent;
import dev.andre.homecontrol.core.DeviceMovedEvent;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DiscoveredDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * What enrollment does on its own as the network changes: merges a receiver that discovery announces into its device,
 * follows a receiver a device carries to the address it announces, and moves a device to the address an adapter
 * proved it answers at. Never creates a device.
 */
final class NetworkChanges {

    private static final Logger log = LoggerFactory.getLogger(NetworkChanges.class);

    private final DeviceRegistry registry;
    private final Discoveries discoveries;
    private final RegistryWork work;
    private final Function<String, Optional<InetAddress>> resolver;

    NetworkChanges(DeviceRegistry registry, Discoveries discoveries, RegistryWork work,
                   Function<String, Optional<InetAddress>> resolver) {
        this.registry = registry;
        this.discoveries = discoveries;
        this.work = work;
        this.resolver = resolver;
    }

    /**
     * Automatic merge (spec §5.1): only into an existing device, never creating one. A receiver
     * a registered device already carries by a stable identity (Cast's mDNS {@code id}) rather
     * than its address is re-pointed and reconnected when it answers at a new one — an adapter
     * matches {@link AdapterDiscovery#identifies} on identity alone, so without this the device would
     * otherwise keep dialling the stale address forever and the receiver could never be re-added.
     */
    void onDiscovered(DeviceDiscoveredEvent event) {
        DiscoveredDevice found = event.device();
        Optional<AdapterDiscovery> announcing = discoveries.discovery(found.adapterId());
        if (announcing.isEmpty()) {
            return;
        }
        AdapterDiscovery discovery = announcing.get();
        Optional<Map<String, String>> settings = discovery.settingsFor(found);
        if (settings.isEmpty()) {
            return;
        }
        work.run(after -> mergeOrRepointLocked(found, discovery, settings.get(), after));
    }

    /** Under the registry lock. */
    private void mergeOrRepointLocked(DiscoveredDevice found, AdapterDiscovery discovery,
                                      Map<String, String> settings, AfterLock after) {
        List<Device> registered = registry.findAll();
        // By identity first: after devices traded addresses, another one is still registered at the receiver's address.
        Optional<Device> carrier = registered.stream().filter(device -> discovery.identifies(device, found)).findFirst()
                .or(() -> registered.stream().filter(device -> discovery.carries(device, found)).findFirst());
        if (carrier.isPresent()) {
            reconnectIfMoved(carrier.get(), found, settings, after);
        } else {
            DeviceMatching.owner(registered, found, discovery.remembersOwnHost()).ifPresent(target -> {
                Device merged = target.withAdapter(found.adapterId(), settings);
                registry.save(merged);
                after.connect(merged);
                log.info("Merged {} receiver {} into {}", found.adapterId(), found.name(), target.name());
            });
        }
    }

    /**
     * Re-points a device's adapter entry to a receiver's new address once mDNS says it moved,
     * and reconnects it there. It stays connected when the host and port the adapter already stored still
     * match, so a routine re-announcement at the same address never tears the connection down.
     * A device that is nothing but the receiver moves with it, so that what has the old address next is not taken for
     * a part of it; one with other connections keeps its address, as they may still work there. A host name stays: the
     * household gave it, and it can follow the device by itself.
     * Under the registry lock.
     */
    private void reconnectIfMoved(Device device, DiscoveredDevice found, Map<String, String> newSettings,
                                  AfterLock after) {
        String adapterId = found.adapterId();
        Map<String, String> current = device.adapterSettings(adapterId);
        boolean moved = !Objects.equals(current.get("host"), newSettings.get("host"))
                || !Objects.equals(current.get("port"), newSettings.get("port"));
        boolean movesAlong = device.adapters().size() == 1 && HostAddresses.isLiteral(device.host());
        String host = movesAlong ? found.host() : device.host();
        if (!moved && host.equalsIgnoreCase(device.host())) {
            return;
        }
        Device updated = new Device(device.id(), device.name(), device.kind(), host,
                moved ? device.withAdapter(adapterId, newSettings).adapters() : device.adapters(), device.lastSeen());
        registry.save(updated);
        if (moved) {
            after.connect(updated);
            log.info("{} receiver for {} answered at a new address; reconnecting", adapterId, device.name());
        } else {
            log.info("{} is registered at {} now, where its {} receiver answers, not at {}", device.name(), host,
                    adapterId, device.host());
        }
    }

    /**
     * Moves a device to the address its adapter proved it answers at, and reconnects it there. A device that was
     * forgotten, lost that adapter, is no longer at the address the proof began from (paired again, or moved by an
     * earlier proof) or no longer holds the settings the proof was made with (paired again in place, with another
     * device's certificate) is left as it is, and so is one whose registered host name resolves to the new address:
     * it is there already. Host names are resolved before the lock. Another device registered at the new address does
     * not stop the move: the proof says that device is not there any more, as when two devices swap addresses.
     */
    void onMoved(DeviceMovedEvent event) {
        if (HostAddresses.resolve(List.of(event.from(), event.host()), resolver).same(event.from(), event.host())) {
            log.debug("Not moving {} to {}: {} is that address", event.deviceId(), event.host(), event.from());
            return;
        }
        work.run(after -> moveLocked(event, after));
    }

    /** Under the registry lock. */
    private void moveLocked(DeviceMovedEvent event, AfterLock after) {
        Optional<Device> registered = registry.findById(event.deviceId())
                .filter(device -> device.hasAdapter(event.adapterId())
                        && device.host().equalsIgnoreCase(event.from())
                        && device.adapterSettings(event.adapterId()).entrySet()
                                .containsAll(event.provedWith().entrySet()));
        if (registered.isEmpty()) {
            log.debug("Not moving {} to {}: it is not at {} as it was proved any more", event.deviceId(),
                    event.host(), event.from());
            return;
        }
        Device device = registered.get();
        Map<String, String> settings = new LinkedHashMap<>(device.adapterSettings(event.adapterId()));
        settings.putAll(event.settings());
        Device moved = new Device(device.id(), device.name(), device.kind(), event.host(),
                device.withAdapter(event.adapterId(), settings).adapters(), device.lastSeen());
        registry.save(moved);
        after.connect(moved);
        log.info("{} answers at {} now, not at {}; moved it there and reconnecting", device.name(), event.host(),
                event.from());
    }
}
