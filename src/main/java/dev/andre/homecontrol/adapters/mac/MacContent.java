package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.core.content.HomeFeed;
import dev.andre.homecontrol.core.playback.DevicePlayback;

import java.util.function.Supplier;

/**
 * What a Mac may read and ask for besides control (ADR 0010): Home Control's rows and playback on itself, each null
 * while the application has none. Looked up per connection, as an {@code ObjectProvider} gives them.
 */
record MacContent(Supplier<HomeFeed> feed, Supplier<DevicePlayback> playback) {

    static final MacContent NONE = new MacContent(() -> null, () -> null);
}
