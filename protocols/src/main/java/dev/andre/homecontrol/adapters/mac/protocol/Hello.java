package dev.andre.homecontrol.adapters.mac.protocol;

import java.util.List;

/** First frame HC sends. {@code clientKey} is null while pairing. The protocol number is always 1. */
public record Hello(String hcVersion, List<String> features, String deviceName, String clientKey) {

    public static final String FEATURE_CONTROL = "control.v1";

    @Override
    public String toString() {
        return "Hello[hcVersion=" + hcVersion + ", features=" + features + ", deviceName=" + deviceName
                + ", clientKey=" + (clientKey == null ? "none" : "stored") + "]";
    }
}
