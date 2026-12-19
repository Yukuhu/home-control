package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DiscoveredDevice;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** Which registered device a paired or discovered adapter belongs to: pure functions over a snapshot, no registry, adapters or DNS. */
final class DeviceMatching {

    private DeviceMatching() {
    }

    /**
     * "A device that must be paired was paired, and we may already know it under another adapter"
     * (spec §5.1): the same host is the same device. The existing device keeps its id, name, kind and
     * adapter order (the first adapter stays primary); the adapter's settings are overlaid so values
     * the pairing does not send (a hand-entered MAC) survive a re-pair.
     */
    // Enrollment.attach's five inputs plus the three it is made pure over (registry, clock, host match).
    @SuppressWarnings("java:S107")
    static Device attach(List<Device> registered, String host, String name, DeviceKind kind, String adapterId,
                         Map<String, String> settings, Instant now, BiPredicate<String, String> sameHost) {
        return attachedTo(registered, host, sameHost)
                .map(existing -> {
                    Map<String, String> merged = new LinkedHashMap<>(existing.adapterSettings(adapterId));
                    merged.putAll(settings);
                    Device extended = existing.withAdapter(adapterId, merged);
                    return new Device(extended.id(), extended.name(), extended.kind(), extended.host(),
                            extended.adapters(), now);
                })
                .orElseGet(() -> new Device(uniqueId(registered, adapterId, host), name, kind, host,
                        Map.of(adapterId, Map.copyOf(settings)), now));
    }

    /** The registered device {@link #attach} adds an adapter paired at {@code host} to: the first one at that host. */
    static Optional<Device> attachedTo(List<Device> registered, String host, BiPredicate<String, String> sameHost) {
        return registered.stream().filter(existing -> sameHost.test(existing.host(), host)).findFirst();
    }

    /**
     * The device a discovered receiver belongs to, for "Add" and the automatic merge. Among devices without the
     * receiver's adapter: the one at the receiver's address; otherwise, only for an adapter that remembers its own
     * address ({@code byName}), the single one with the receiver's name, unless that name or that address belongs to
     * another registered device, where the receiver would belong instead.
     */
    static Optional<Device> owner(List<Device> registered, DiscoveredDevice found, boolean byName) {
        List<Device> candidates = registered.stream().filter(device -> !device.hasAdapter(found.adapterId())).toList();
        return pick(candidates, found.host(), found.name(), Device::host, Device::name, byName,
                chosen -> registered.stream().anyMatch(other -> !other.id().equals(chosen.id())
                        && (sameName(other.name(), found.name()) || other.host().equalsIgnoreCase(found.host()))));
    }

    /**
     * The receiver a newly adopted device absorbs: the same rule, seen from the device. The one at its address;
     * otherwise ({@code byName}) the single one with its name, unless another registered device shares that name or
     * sits at that receiver's address.
     */
    static Optional<DiscoveredDevice> absorbable(Device device, List<DiscoveredDevice> receivers, List<Device> others,
                                                 boolean byName) {
        return pick(receivers, device.host(), device.name(), DiscoveredDevice::host, DiscoveredDevice::name, byName,
                chosen -> others.stream().anyMatch(other ->
                        sameName(other.name(), device.name()) || other.host().equalsIgnoreCase(chosen.host())));
    }

    /** Same address first; otherwise, when allowed, the single same-named candidate, unless it belongs elsewhere. */
    private static <T> Optional<T> pick(List<T> candidates, String host, String name, Function<T, String> hostOf,
                                        Function<T, String> nameOf, boolean byName, Predicate<T> belongsElsewhere) {
        Optional<T> byHost = candidates.stream().filter(c -> hostOf.apply(c).equalsIgnoreCase(host)).findFirst();
        if (byHost.isPresent() || !byName) {
            return byHost;
        }
        List<T> named = candidates.stream().filter(c -> sameName(nameOf.apply(c), name)).toList();
        if (named.size() != 1 || belongsElsewhere.test(named.getFirst())) {
            return Optional.empty();
        }
        return Optional.of(named.getFirst());
    }

    static boolean sameName(String a, String b) {
        return a != null && b != null && a.strip().equalsIgnoreCase(b.strip());
    }

    /** The re-paired adapters replace their old entries; every other adapter stays, in its place. */
    static Device keepOtherAdapters(Device existing, Device adopted) {
        Map<String, Map<String, String>> merged = new LinkedHashMap<>(existing.adapters());
        merged.putAll(adopted.adapters());
        return new Device(adopted.id(), adopted.name(), existing.kind(), adopted.host(), merged, adopted.lastSeen());
    }

    static String uniqueId(List<Device> registered, String adapterId, String host) {
        String base = adapterId + "-" + host.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-").replaceFirst("^-", "").replaceFirst("-$", "");
        Set<String> taken = registered.stream().map(Device::id).collect(Collectors.toSet());
        String id = base;
        for (int n = 2; taken.contains(id); n++) {
            id = base + "-" + n;
        }
        return id;
    }
}
