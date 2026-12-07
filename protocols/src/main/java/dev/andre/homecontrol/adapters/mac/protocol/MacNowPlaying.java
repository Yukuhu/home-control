package dev.andre.homecontrol.adapters.mac.protocol;

/** What the Mac is playing. {@code state} is the wire string as received; a newer Mac may send new values. */
public record MacNowPlaying(String title, String state, Double positionSeconds, Double durationSeconds) {
}
