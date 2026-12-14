package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.content.JellyfinAccess;
import dev.andre.homecontrol.core.playback.DevicePlayback;

import java.util.function.Supplier;

/**
 * What a Mac may read and ask for besides control: Home Control's rows and playback on itself (ADR 0010), and Home
 * Control's Jellyfin server, approvals and links (ADR 0011), each null while the application has none. Looked up per
 * connection, as an {@code ObjectProvider} gives them.
 */
record MacContent(Supplier<HomeFeed> feed, Supplier<DevicePlayback> playback, Supplier<JellyfinAccess> jellyfin) {

    static final MacContent NONE = new MacContent(() -> null, () -> null, () -> null);
}
