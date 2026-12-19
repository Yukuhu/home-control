package dev.andre.homecontrol.core;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * The only way devices are added, merged, split or forgotten. Each change is saved to the registry and the devices it
 * touched are reconnected.
 */
public interface DeviceEnrollment {

    /**
     * Registers a freshly paired device and brings it up. Adapters the registry already has for this id (a Cast entry
     * on a re-paired Shield) are kept, and pairing-free receivers seen at the same address or under the same name are
     * merged in.
     */
    void adopt(Device device);

    /**
     * Registers a device a pairing has just proved, as {@link #adopt} does, but lets {@code pairing} make it from the
     * registered devices under the registry lock, so no device is registered, moved or forgotten between what it sees
     * and the save. A pairing that proves which device it reached (an Android TV's server certificate) lands on that
     * device wherever it was registered. {@code pairing} may store a credential under the id it picks before it
     * returns. Returns the device as saved.
     */
    Device adoptPaired(Function<List<Device>, Device> pairing);

    /**
     * For prompt-paired adapters (webOS, Tizen, Mac): adds {@code adapterId} to the registered device at {@code host},
     * or registers a new device there, and (re)connects it. Like {@link #adopt}, it merges in the pairing-free
     * receivers at that address as well. The adapter's settings are what {@code pairing} makes, under the registry
     * lock as {@link #adoptPaired} does, of those the device there has for it (none for a new device), and they
     * overlay them. A key {@code pairing} stores there under the reference they name is saved with the device: a
     * forget comes before both, and the pairing then makes a new device, or after both, and takes the key along.
     */
    Device attach(String host, String name, DeviceKind kind, String adapterId,
                  UnaryOperator<Map<String, String>> pairing);

    /** The setup page's "Add": merge into the matching device, or register a new one. */
    Device addDiscovered(String adapterId, String host, int port);

    /**
     * Lets each of the device's adapters forget its pairing, removes the device, then disconnects it and publishes a
     * {@link DeviceForgottenEvent}. If either of the first two fails, the device stays registered and connected. An
     * unknown id is a no-op.
     */
    void forget(String id);

    /** Moves every adapter of {@code source} into {@code target} and removes {@code source}. */
    Device merge(String targetId, String sourceId);

    /** Moves one adapter out of a device into a new device of its own. */
    Device split(String id, String adapterId);

    /** Discovered devices that need the pairing flow. */
    List<DiscoveredDevice> pairable();

    /** Pairing-free devices on the network that no registered device carries yet. */
    List<DiscoveredDevice> addable();
}
