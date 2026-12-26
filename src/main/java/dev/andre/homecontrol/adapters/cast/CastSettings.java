package dev.andre.homecontrol.adapters.cast;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DiscoveredDevice;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The Cast adapter's per-device settings, as stored under {@code adapters.cast}. {@code host} is
 * the receiver's own address: a receiver merged into a device by name can live at another
 * address than the device, so connections go to this host, never blindly to the device's.
 */
public record CastSettings(int port, String castId, String model, String host) {

    public static final String ADAPTER_ID = "cast";
    public static final int DEFAULT_PORT = 8009;
    static final String PORT_KEY = "port";
    static final String CAST_ID = "castId";
    static final String MODEL_KEY = "model";
    static final String HOST_KEY = "host";

    public static CastSettings of(Device device) {
        if (!device.hasAdapter(ADAPTER_ID)) {
            throw new IllegalArgumentException("Device " + device.id() + " has no cast adapter");
        }
        Map<String, String> settings = device.adapterSettings(ADAPTER_ID);
        int port = Integer.parseInt(settings.getOrDefault(PORT_KEY, String.valueOf(DEFAULT_PORT)));
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException(
                    "Device " + device.id() + " has a cast port outside 1-65535: " + port);
        }
        return new CastSettings(port, settings.get(CAST_ID), settings.get(MODEL_KEY), hostOf(device));
    }

    /** The receiver's address; entries written without one live at the device's address. */
    static String hostOf(Device device) {
        return device.adapterSettings(ADAPTER_ID).getOrDefault(HOST_KEY, device.host());
    }

    /** Whether {@code found} is the receiver: by mDNS {@code id}, which survives an address change, else by address. */
    static boolean isReceiver(String castId, String host, DiscoveredDevice found) {
        return hasId(castId, found) || host.equalsIgnoreCase(found.host());
    }

    /** Whether {@code found} announces the mDNS {@code id} stored for a receiver; false when none is stored. */
    static boolean hasId(String castId, DiscoveredDevice found) {
        return castId != null && castId.equals(found.attributes().get("id"));
    }

    /** mDNS TXT {@code id} is the receiver's stable UUID; {@code md} its model name. */
    public static CastSettings from(DiscoveredDevice found) {
        return new CastSettings(found.port(), found.attributes().get("id"), found.attributes().get("md"), found.host());
    }

    public Map<String, String> toMap() {
        Map<String, String> map = new LinkedHashMap<>();
        if (host != null) {
            map.put(HOST_KEY, host);
        }
        map.put(PORT_KEY, String.valueOf(port));
        if (castId != null) {
            map.put(CAST_ID, castId);
        }
        if (model != null) {
            map.put(MODEL_KEY, model);
        }
        return map;
    }
}
