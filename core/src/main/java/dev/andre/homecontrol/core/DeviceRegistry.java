package dev.andre.homecontrol.core;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface DeviceRegistry {

    List<Device> findAll();

    /**
     * Whether the registry has been saved: false until the first device is, and when its file is gone, as after a
     * partial restore. An empty registry that was saved exists.
     */
    boolean exists();

    Optional<Device> findById(String id);

    /** The most recently paired device, by {@link Device#lastSeen}: the dashboard's default selection. */
    Optional<Device> first();

    /** Saves {@code device}, replacing the entry with its id: {@link #replace} with this one device. */
    void save(Device device);

    /** Removes the entry with this id: {@link #replace} with this one id. */
    void delete(String id);

    /**
     * Saves {@code saved} and deletes {@code deleted} in one write: all of it reaches the store, or none. Each saved
     * device replaces the entry with its id. An id saved twice, or both saved and deleted, is refused before anything
     * is written.
     */
    void replace(Collection<Device> saved, Collection<String> deleted);
}
