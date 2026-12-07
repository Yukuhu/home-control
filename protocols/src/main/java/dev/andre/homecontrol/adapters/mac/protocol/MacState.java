package dev.andre.homecontrol.adapters.mac.protocol;

/** The Mac's state as last reported; {@code nowPlaying} may be null. */
public record MacState(String currentApp, boolean powerOn, MacNowPlaying nowPlaying) {
}
