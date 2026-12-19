package dev.andre.homecontrol.core;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The only thing that speaks a device protocol. One bean per protocol family; a
 * {@link Device} lists the adapter ids that apply to it with per-adapter settings. How the adapter finds devices and
 * how its entries merge is {@link AdapterDiscovery}'s.
 */
public interface DeviceAdapter {

    /** Stable key used in {@code Device.adapters} and in registry files, e.g. {@code androidtv}. */
    String id();

    /** The family a device created by this adapter alone belongs to. */
    DeviceKind kind();

    Set<Capability> capabilities(Device device);

    /**
     * Brings the device up and returns immediately. {@code onChange} is called with every state
     * transition, including the first; the handle keeps reconnecting until closed.
     */
    DeviceHandle connect(Device device, Consumer<DeviceState> onChange);

    /**
     * What the device package calls: like {@link #connect(Device, Consumer)}, for adapters whose
     * handles learn settings while connected and store them through {@code learned}. Default:
     * ignores {@code learned}.
     */
    default DeviceHandle connect(Device device, Consumer<DeviceState> onChange, LearnedSettings learned) {
        return connect(device, onChange);
    }

    /** Whether and how this adapter reports the foreground app; the deep-link test words its answer by it. */
    default ForegroundAppReporting foregroundAppReporting(Device device) {
        return ForegroundAppReporting.NONE;
    }

    /**
     * Removes credentials this adapter stored for the device. Runs under the registry lock, so local work only:
     * anything that waits on the network or on another process belongs in {@link #afterForget}. Default: nothing to
     * remove.
     */
    default void forget(Device device) {
    }

    /**
     * Work outside this process once the device is forgotten, such as unpairing a speaker on the host. It runs after
     * the registry lock is released, the connection is closed and the screens are told, so it may wait. A failure is
     * logged, and the device stays forgotten. Default: nothing to do.
     */
    default void afterForget(Device device) {
    }

    /**
     * Checks this adapter's settings of a registered device at startup. Throws {@link IllegalArgumentException} with
     * the reason when they cannot work. Default: nothing to check.
     */
    default void validate(Device device) {
    }

    /**
     * Brings this adapter's settings of a registered device up to date at startup, for example by renaming a setting an
     * older version wrote. Startup saves a changed result. Must be idempotent. Runs only while the adapter's module is
     * on; a pairing key in the registry is moved whatever module is on, by {@link StoredPairingKeys}. Default:
     * unchanged.
     */
    default Device migrate(Device device) {
        return device;
    }

    /**
     * Removes at startup the credentials this adapter stored for devices that {@code registered}, every device of the
     * registry after {@link #migrate}, does not hold. Not called when the registry does not {@link
     * DeviceRegistry#exists exist}. Default: nothing to remove.
     */
    default void retainCredentials(List<Device> registered) {
    }

}
