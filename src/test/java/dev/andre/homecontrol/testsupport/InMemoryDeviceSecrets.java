package dev.andre.homecontrol.testsupport;

import dev.andre.homecontrol.core.DeviceSecrets;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** {@link DeviceSecrets} in memory, for adapter tests that do not need secrets.json. */
public final class InMemoryDeviceSecrets implements DeviceSecrets {

    private final Map<String, String> values = new ConcurrentHashMap<>();
    private final AtomicInteger removals = new AtomicInteger();

    @Override
    public Optional<String> deviceSecret(String name) {
        return Optional.ofNullable(values.get(require(name)));
    }

    @Override
    public void putDeviceSecret(String name, String value) {
        values.put(require(name), value);
    }

    @Override
    public void removeDeviceSecrets(Collection<String> names) {
        removals.incrementAndGet();
        names.forEach(name -> values.remove(require(name)));
    }

    @Override
    public Set<String> deviceSecretNames() {
        return Set.copyOf(values.keySet());
    }

    /** Everything stored, by name. */
    public Map<String, String> all() {
        return Map.copyOf(values);
    }

    /** How often {@link #removeDeviceSecrets} was called: {@code SecretStore} writes secrets.json once a call. */
    public int removals() {
        return removals.get();
    }

    private static String require(String name) {
        if (name == null || !name.startsWith(PREFIX)) {
            throw new IllegalArgumentException("Not a device secret name");
        }
        return name;
    }
}
