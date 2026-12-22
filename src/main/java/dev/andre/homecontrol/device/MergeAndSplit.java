package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.AdapterNames;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceAdapter;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceRegistry;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * Merging two devices into one and splitting a connection off into a device of its own, as the setup page asks. Each
 * decides and saves with one registry write under the registry lock, and reconnects after it.
 */
final class MergeAndSplit {

    private static final String NO_DEVICE_PREFIX = "No device with id ";

    private final DeviceRegistry registry;
    private final Map<String, DeviceAdapter> adapters;
    private final Discoveries discoveries;
    private final RegistryWork work;
    private final Function<String, Optional<InetAddress>> resolver;

    MergeAndSplit(DeviceRegistry registry, Map<String, DeviceAdapter> adapters, Discoveries discoveries,
                  RegistryWork work, Function<String, Optional<InetAddress>> resolver) {
        this.registry = registry;
        this.adapters = adapters;
        this.discoveries = discoveries;
        this.work = work;
        this.resolver = resolver;
    }

    /**
     * Moves every adapter of {@code source} into {@code target} and removes {@code source}. An adapter that dials the
     * device's own address moves only to a device at the same address; host names are resolved before the lock.
     */
    Device merge(String targetId, String sourceId) {
        if (targetId.equals(sourceId)) {
            throw new IllegalArgumentException("Pick two different devices to merge");
        }
        HostAddresses addresses = HostAddresses.resolve(registry.findAll().stream()
                .filter(device -> device.id().equals(targetId) || device.id().equals(sourceId))
                .map(Device::host).toList(), resolver);
        return work.call(after -> mergeLocked(targetId, sourceId, addresses, after));
    }

    /** Under the registry lock. */
    private Device mergeLocked(String targetId, String sourceId, HostAddresses addresses, AfterLock after) {
        Device target = registry.findById(targetId)
                .orElseThrow(() -> new DeviceNotFoundException(NO_DEVICE_PREFIX + targetId));
        Device source = registry.findById(sourceId)
                .orElseThrow(() -> new DeviceNotFoundException(NO_DEVICE_PREFIX + sourceId));
        Device merged = target;
        for (Map.Entry<String, Map<String, String>> entry : source.adapters().entrySet()) {
            String adapterId = entry.getKey();
            if (target.hasAdapter(adapterId)) {
                throw new IllegalArgumentException(target.name() + " already has a " + adapterId + " connection");
            }
            if (adapters.get(adapterId) == null) {
                // Its pairing may be bound to the source's id (Android TV's is), so it stays where it is.
                throw switchedOff(adapterId);
            }
            if (discoveries.boundToDeviceId(adapterId)) {
                throw new IllegalArgumentException("Merge the other way round: the " + adapterId
                        + " pairing of " + source.name() + " only works under its own id");
            }
            if (!discoveries.remembersOwnHost(adapterId) && !addresses.same(source.host(), target.host())) {
                throw new IllegalArgumentException("The " + adapterId + " connection of " + source.name()
                        + " only works at " + source.host() + ", and " + target.name() + " is at " + target.host());
            }
            merged = merged.withAdapter(adapterId, entry.getValue());
        }
        // One write, so a merge that cannot be saved leaves both devices as they were. Credentials move with the
        // settings, so the source is removed WITHOUT adapter.forget().
        registry.replace(List.of(merged), List.of(sourceId));
        // After the write, so a merge that cannot be saved leaves the source connected.
        after.remove(sourceId);
        after.connect(merged);
        return merged;
    }

    /** Moves one adapter out of a device into a new device of its own. */
    Device split(String id, String adapterId) {
        return work.call(after -> splitLocked(id, adapterId, after));
    }

    /** Under the registry lock. */
    private Device splitLocked(String id, String adapterId, AfterLock after) {
        Device device = registry.findById(id)
                .orElseThrow(() -> new DeviceNotFoundException(NO_DEVICE_PREFIX + id));
        if (!device.hasAdapter(adapterId)) {
            throw new IllegalArgumentException(device.name() + " has no " + AdapterNames.of(adapterId) + " connection");
        }
        if (device.adapters().size() < 2) {
            throw new IllegalArgumentException(device.name() + " has only one connection; there is nothing to split");
        }
        DeviceAdapter adapter = adapters.get(adapterId);
        if (adapter == null) {
            throw switchedOff(adapterId);
        }
        if (discoveries.boundToDeviceId(adapterId)) {
            throw new IllegalArgumentException("The " + AdapterNames.of(adapterId) + " pairing belongs to " + device.name()
                    + " and cannot be split off; split the other connections instead");
        }
        Map<String, Map<String, String>> remaining = new LinkedHashMap<>(device.adapters());
        remaining.remove(adapterId);
        Device rest = new Device(device.id(), device.name(), device.kind(), device.host(), remaining, device.lastSeen());
        // A receiver merged in from another address takes that address with it.
        String host = discoveries.discovery(adapterId)
                .map(discovery -> discovery.hostOf(device))
                .orElse(device.host());
        Device split = new Device(DeviceMatching.uniqueId(registry.findAll(), adapterId, host),
                device.name() + " (" + AdapterNames.of(adapterId) + ")",
                adapter.kind(), host,
                Map.of(adapterId, device.adapterSettings(adapterId)), device.lastSeen());
        // One write, so a split that cannot be saved leaves the device whole and connected.
        registry.replace(List.of(rest, split), List.of());
        after.connect(rest);
        after.connect(split);
        return split;
    }

    private static IllegalArgumentException switchedOff(String adapterId) {
        return new IllegalArgumentException("The " + AdapterNames.of(adapterId) + " module is switched off");
    }
}
