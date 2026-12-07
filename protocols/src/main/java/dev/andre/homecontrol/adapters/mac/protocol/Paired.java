package dev.andre.homecontrol.adapters.mac.protocol;

/** Pairing succeeded; {@code clientKey} is a device secret. */
public record Paired(String clientKey, String name) {

    @Override
    public String toString() {
        return "Paired[name=" + name + "]";
    }
}
