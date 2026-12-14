package dev.andre.homecontrol.adapters.mac.protocol;

import java.util.List;

/** First frame HC sends. {@code clientKey} is null while pairing. The protocol number is always 1. */
public record Hello(String hcVersion, List<String> features, String deviceName, String clientKey) {

    public static final String FEATURE_CONTROL = "control.v1";
    /** Home Control's rows ({@code feed.snapshot}, {@code feed.rail}). */
    public static final String FEATURE_FEED = "feed.v1";
    /** The Mac's requests ({@code play}, {@code preview}, {@code refresh}) and Home Control's answers. */
    public static final String FEATURE_REQUESTS = "requests.v1";
    /** The Jellyfin server and user Home Control tells the Mac, and the Quick Connect codes it approves. */
    public static final String FEATURE_JELLYFIN = "jellyfin.v1";

    @Override
    public String toString() {
        return "Hello[hcVersion=" + hcVersion + ", features=" + features + ", deviceName=" + deviceName
                + ", clientKey=" + (clientKey == null ? "none" : "stored") + "]";
    }
}
