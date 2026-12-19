package dev.andre.homecontrol.device;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceAdapter;
import dev.andre.homecontrol.core.DeviceForgottenEvent;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStateChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

import java.util.ArrayList;
import java.util.List;

/**
 * What one enrollment operation does to the connections and the screens once the registry lock is released. Filled
 * under the lock, where {@link #connect} and {@link #remove} begin and end connections in the registry's order;
 * {@link RegistryWork} runs it after the lock.
 */
final class AfterLock {

    private static final Logger log = LoggerFactory.getLogger(AfterLock.class);

    private final DeviceConnections connections;
    private final ApplicationEventPublisher events;
    private final List<DeviceConnections.Connecting> connects = new ArrayList<>();
    private final List<String> removed = new ArrayList<>();
    private final List<String> forgotten = new ArrayList<>();
    private final List<Unfinished> unfinished = new ArrayList<>();

    AfterLock(DeviceConnections connections, ApplicationEventPublisher events) {
        this.connections = connections;
        this.events = events;
    }

    /** An adapter's work outside the process for a device it forgot under the lock. */
    private record Unfinished(DeviceAdapter adapter, Device device) {
    }

    void connect(Device device) {
        connects.add(connections.begin(device));
    }

    void remove(String id) {
        connections.end(id);
        removed.add(id);
    }

    /** Removes the device as {@link #remove} does, and tells whoever kept something for it that it is gone. */
    void forget(String id) {
        remove(id);
        forgotten.add(id);
    }

    /** Lets {@code adapter} finish forgetting {@code device} once everything else is done. */
    void finishForgetting(DeviceAdapter adapter, Device device) {
        unfinished.add(new Unfinished(adapter, device));
    }

    void run() {
        removed.forEach(connections::closeRetired);
        connects.forEach(connections::complete);
        removed.forEach(id -> events.publishEvent(new DeviceStateChangedEvent(id, DeviceState.initial())));
        forgotten.forEach(id -> events.publishEvent(new DeviceForgottenEvent(id)));
        // Last: unpairing on the host may wait for another process, and the screens already show the device gone.
        unfinished.forEach(AfterLock::finishForgetting);
    }

    /** In the forgetting caller's thread, before {@code forget} returns: a failure is logged, the device stays gone. */
    private static void finishForgetting(Unfinished unfinished) {
        DeviceAdapter adapter = unfinished.adapter();
        try {
            adapter.afterForget(unfinished.device());
        } catch (RuntimeException e) {
            log.warn("Could not finish forgetting {} through the {} adapter: {}", unfinished.device().name(),
                    adapter.id(), e.toString());
            log.debug("The {} adapter's failure to finish forgetting", adapter.id(), e);
        }
    }
}
