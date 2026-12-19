package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.AdapterDiscovery;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceAdapter;
import dev.andre.homecontrol.core.DiscoveredDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * What the adapters that take part in discovery see on the network, and how it relates to the registered devices.
 * {@link #discovered} and {@link #pairable} ask the adapters what they see, so they run before the registry lock; the
 * rest judges the lists it is given. Nothing here changes the registry.
 */
final class Discoveries {

    private static final Logger log = LoggerFactory.getLogger(Discoveries.class);

    /** The adapters that take part in discovery and merging, by id; an adapter that is not one sees nothing. */
    private final Map<String, AdapterDiscovery> byAdapter = new LinkedHashMap<>();

    Discoveries(Collection<DeviceAdapter> adapters) {
        adapters.forEach(adapter -> {
            if (adapter instanceof AdapterDiscovery discovery) {
                byAdapter.put(adapter.id(), discovery);
            }
        });
    }

    /** The adapter's part in discovery; empty when it is switched off or takes no part. */
    Optional<AdapterDiscovery> discovery(String adapterId) {
        return Optional.ofNullable(byAdapter.get(adapterId));
    }

    /** What every adapter found; one whose discovery fails hides only its own devices, not the setup page. */
    List<DiscoveredDevice> discovered() {
        List<DiscoveredDevice> found = new ArrayList<>();
        byAdapter.forEach((adapterId, discovery) -> {
            try {
                found.addAll(discovery.discovered());
            } catch (RuntimeException e) {
                log.warn("Leaving out what the {} adapter discovered: {}", adapterId, e.toString());
                log.debug("The {} adapter's discovery failure", adapterId, e);
            }
        });
        return List.copyOf(found);
    }

    /** Discovered devices that need the pairing flow. */
    List<DiscoveredDevice> pairable() {
        return discovered().stream().filter(found -> !pairingFree(found)).toList();
    }

    /** Pairing-free devices among {@code visible} that no registered device carries yet. */
    List<DiscoveredDevice> addable(List<DiscoveredDevice> visible, List<Device> registered) {
        return visible.stream()
                .filter(this::pairingFree)
                .filter(found -> !isRegistered(registered, found))
                .toList();
    }

    private boolean pairingFree(DiscoveredDevice found) {
        AdapterDiscovery discovery = byAdapter.get(found.adapterId());
        return discovery != null && discovery.settingsFor(found).isPresent();
    }

    /** True when the adapter's entry keeps its own address, so it may join a device at another one (Cast). */
    boolean remembersOwnHost(String adapterId) {
        AdapterDiscovery discovery = byAdapter.get(adapterId);
        return discovery != null && discovery.remembersOwnHost();
    }

    /** True when the adapter keeps its pairing under the device id, so its entry never moves to another id. */
    boolean boundToDeviceId(String adapterId) {
        AdapterDiscovery discovery = byAdapter.get(adapterId);
        return discovery != null && discovery.credentialsBoundToDeviceId();
    }

    /**
     * Registered once any device carries it through its adapter — judged by the adapter, at
     * the address (or identity) that adapter entry remembers, not the device's own address.
     * That includes a device split off earlier, which is why a split is never merged back
     * automatically.
     */
    boolean isRegistered(List<Device> registered, DiscoveredDevice found) {
        AdapterDiscovery discovery = byAdapter.get(found.adapterId());
        return discovery != null && registered.stream().anyMatch(device -> discovery.carries(device, found));
    }

    /**
     * For each pairing-free adapter the adopted device lacks: the addable receiver at its
     * address, or else the single receiver with its name — and only when no other registered
     * device shares that name or that receiver's address, where it would belong instead.
     * Under the registry lock, from the receivers seen before it and the devices registered now.
     */
    Device absorbAddable(Device device, List<DiscoveredDevice> visible, List<Device> registered) {
        List<Device> others = registered.stream()
                .filter(other -> !other.id().equals(device.id()))
                .toList();
        Map<String, List<DiscoveredDevice>> addableByAdapter = addable(visible, registered).stream()
                .collect(Collectors.groupingBy(DiscoveredDevice::adapterId, LinkedHashMap::new, Collectors.toList()));
        Device result = device;
        for (Map.Entry<String, List<DiscoveredDevice>> entry : addableByAdapter.entrySet()) {
            if (result.hasAdapter(entry.getKey())) {
                continue;
            }
            AdapterDiscovery discovery = byAdapter.get(entry.getKey());
            Optional<DiscoveredDevice> match = DeviceMatching.absorbable(result, entry.getValue(), others,
                    discovery.remembersOwnHost());
            if (match.isPresent()) {
                result = result.withAdapter(entry.getKey(), discovery.settingsFor(match.get()).orElseThrow());
            }
        }
        return result;
    }
}
