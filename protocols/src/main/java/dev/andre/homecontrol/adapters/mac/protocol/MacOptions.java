package dev.andre.homecontrol.adapters.mac.protocol;

import java.time.Duration;

/** The Mac Media Center's control port and the waits for connecting and for an answer. */
public record MacOptions(int port, Duration connectTimeout, Duration requestTimeout) {
}
