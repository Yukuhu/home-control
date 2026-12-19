package dev.andre.homecontrol.core;

import java.util.List;

/**
 * The pairing keys that device entries name, looked after by the device package whatever adapter module is on: moved
 * out of the registry at startup and removed with their device, or at startup once no device names them, so they stay
 * encrypted at rest and leave with it (ADR 0002). Called under the registry lock, so an implementation does local work
 * only.
 */
public interface StoredPairingKeys {

    /** Looks after no keys: for wiring whose devices hold none. */
    StoredPairingKeys NONE = new StoredPairingKeys() {
    };

    /** Moves a key an entry still holds in the registry into a device secret. Idempotent; startup saves a change. */
    default Device migrate(Device device) {
        return device;
    }

    /**
     * Removes the keys {@code device}'s entries name, unless another of the {@code registered} devices names one.
     * Throws when a key cannot be removed, before anything else of the forget is done.
     */
    default void forget(Device device, List<Device> registered) {
    }

    /**
     * Removes the keys that none of the {@code registered} devices names: once at startup, after every entry is
     * migrated and before anything connects or pairs. Leaves every key while no device is registered.
     */
    default void removeUnnamed(List<Device> registered) {
    }
}
