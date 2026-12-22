package dev.andre.homecontrol.adapters.tizen.protocol;

import java.time.Duration;

/**
 * Where a Samsung TV's remote socket over TLS, its REST API and its DIAL server listen, the name it shows, and how long
 * to wait. A TV without the TLS socket has its remote socket on the REST API's port ({@link TizenChannel}).
 */
public record TizenOptions(int port, int restPort, int dialPort, String clientName, Duration connectTimeout,
                           Duration requestTimeout) {
}
