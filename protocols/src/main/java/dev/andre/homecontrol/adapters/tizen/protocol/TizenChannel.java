package dev.andre.homecontrol.adapters.tizen.protocol;

/**
 * How a Samsung TV takes its remote-control WebSocket, which its {@link TizenDeviceInfo#channel() device info} says. A
 * token never crosses the network in clear: there is no {@link #WS} connection with one.
 */
public enum TizenChannel {

    /** Over TLS, on 8002, with a token that proves an earlier Allow. */
    WSS("wss"),
    /** In clear, on the REST API's port 8001: sets without token support, from before 2018. */
    WS("ws");

    private final String scheme;

    TizenChannel(String scheme) {
        this.scheme = scheme;
    }

    /** The URI scheme, which the settings of a paired TV name too. */
    public String scheme() {
        return scheme;
    }

    int port(TizenOptions options) {
        return this == WSS ? options.port() : options.restPort();
    }
}
