package dev.andre.homecontrol.core.content;

import dev.andre.homecontrol.core.playback.ContentItem;

import java.net.URI;

/**
 * A tile of {@link HomeFeed}: the item, the name of the service it plays in, and its artwork as a device fetches it
 * itself ({@link ContentSource#deviceArtwork}), or null where there is none.
 */
public record FeedTile(ContentItem item, String service, URI artwork, URI backdrop) {
}
