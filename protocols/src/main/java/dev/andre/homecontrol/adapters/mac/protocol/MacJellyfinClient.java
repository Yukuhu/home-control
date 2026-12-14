package dev.andre.homecontrol.adapters.mac.protocol;

/** The Mac's Jellyfin app as the Mac reports it ({@code jellyfin.v1}): its device id and the user it signed in as. */
public record MacJellyfinClient(String deviceId, String userId) {
}
