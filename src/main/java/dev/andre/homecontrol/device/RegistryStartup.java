package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceAdapter;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.StoredPairingKeys;
import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.storage.StorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/** What enrollment does once, at startup, with the devices the registry holds. */
final class RegistryStartup {

    private static final Logger log = LoggerFactory.getLogger(RegistryStartup.class);

    private final DeviceRegistry registry;
    private final Map<String, DeviceAdapter> adapters;
    private final StoredPairingKeys pairingKeys;
    private final RegistryWork work;

    RegistryStartup(DeviceRegistry registry, Map<String, DeviceAdapter> adapters, StoredPairingKeys pairingKeys,
                    RegistryWork work) {
        this.registry = registry;
        this.adapters = adapters;
        this.pairingKeys = pairingKeys;
        this.work = work;
    }

    /**
     * Checks every entry of a running adapter before anything connects, so a bad one stops startup. Then brings each
     * device's settings up to date and connects it, and lets each adapter remove the credentials no entry holds. An
     * entry of a switched-off module is left as it is until its module is on, but for its pairing key, which moves
     * out of the registry whatever module is on; before anything connects, the pairing keys no entry names are
     * removed. A registry that was never saved, or whose file is gone, says nothing about which credentials are in
     * use: then none is removed.
     */
    void start() {
        List<Device> registered = registry.findAll();
        registered.forEach(this::validate);
        List<Device> current = work.call(after -> {
            List<Device> migrated = registered.stream().map(this::migrate).toList();
            removeUnnamedPairingKeys(migrated);
            migrated.forEach(after::connect);
            return migrated;
        });
        if (registry.exists()) {
            adapters.values().forEach(adapter -> retainCredentials(adapter, current));
        } else {
            log.info("No device registry has been saved, so every adapter keeps the credentials it stored");
        }
    }

    /**
     * Housekeeping: a failure is logged, and startup goes on. Under the lock, once every key is under the reference its
     * entry names, and before anything connects: a Tizen TV stores a new token before its entry names it.
     */
    private void removeUnnamedPairingKeys(List<Device> registered) {
        try {
            pairingKeys.removeUnnamed(registered);
        } catch (RuntimeException e) {
            log.warn("Could not remove the pairing keys that no registered device names", e);
        }
    }

    /** Housekeeping: a failure is logged, and startup goes on. */
    private static void retainCredentials(DeviceAdapter adapter, List<Device> registered) {
        try {
            adapter.retainCredentials(registered);
        } catch (RuntimeException e) {
            log.warn("Could not remove the {} adapter's unused credentials", adapter.id(), e);
        }
    }

    private void validate(Device device) {
        for (String adapterId : device.adapters().keySet()) {
            DeviceAdapter adapter = adapters.get(adapterId);
            if (adapter == null) {
                continue;
            }
            try {
                adapter.validate(device);
            } catch (IllegalArgumentException e) {
                throw new StorageException("Invalid device record " + device.id() + " in " + DataDirectory.DEVICES
                        + ": " + e.getMessage() + "; fix or delete it", e);
            }
        }
    }

    /** Under the registry lock. */
    private Device migrate(Device device) {
        // Whatever module is on: a key a switched-off TV still holds in devices.json moves into secrets.json too.
        Device migrated = pairingKeys.migrate(device);
        for (String adapterId : device.adapters().keySet()) {
            DeviceAdapter adapter = adapters.get(adapterId);
            if (adapter != null) {
                migrated = adapter.migrate(migrated);
            }
        }
        if (!migrated.equals(device)) {
            registry.save(migrated);
        }
        return migrated;
    }
}
