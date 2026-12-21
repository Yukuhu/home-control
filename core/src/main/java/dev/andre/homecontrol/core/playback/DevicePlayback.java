package dev.andre.homecontrol.core.playback;

/**
 * Playback a device asks for on itself, such as a Mac pressing OK on a tile (ADR 0010). Each method names the device
 * it acts on; nothing here plays on another one.
 */
public interface DevicePlayback {

    /** Whether the item plays on the device, by its capabilities alone. Pure: no I/O. */
    Playable playableHere(String deviceId, ContentItem item);

    /** How the item would play on the device now, without playing it. May do I/O through resolvers. */
    Preview preview(String deviceId, ContentItem item);

    /** Plays the item on the device, from its start if {@code fromStart}. Commands are ephemeral: nothing is retried. */
    Outcome play(String deviceId, ContentItem item, boolean fromStart);

    /**
     * {@code YES}: a route plays it. {@code START_PAGE}: the first route only opens the service's start page.
     * {@code MAYBE}: only a resolver can tell (a source's own reference). {@code NO}: nothing routes it.
     */
    enum Playable { YES, START_PAGE, MAYBE, NO }

    /**
     * The verdict, and the first route's key and description; both null when nothing routes, with the reason. The
     * description of an item that plays another, as a TV series plays its next episode, begins with that one's name.
     */
    record Preview(Playable playable, String routeKey, String description, String reason) {
    }

    enum Failure { NOT_PLAYABLE_HERE, NOT_FOUND, UNREACHABLE, FAILED }

    sealed interface Outcome {
        record Played(String routeKey) implements Outcome {
        }

        /** {@code reason} is English, for the device to show. */
        record Failed(Failure failure, String reason) implements Outcome {
        }
    }
}
