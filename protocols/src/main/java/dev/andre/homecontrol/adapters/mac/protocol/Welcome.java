package dev.andre.homecontrol.adapters.mac.protocol;

import java.util.List;

/** The Mac accepted a paired client's {@code hello}. */
public record Welcome(int protocol, String mmcVersion, String name, List<String> features) {
}
