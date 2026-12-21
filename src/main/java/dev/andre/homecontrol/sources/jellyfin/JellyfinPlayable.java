package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.playback.SourceRef;

/**
 * Jellyfin's references: what the library offers ({@link InLibrary}), and what {@link JellyfinPlayableResolver} turns
 * that into at play time.
 */
public sealed interface JellyfinPlayable extends SourceRef {

    /** What a rail or a search offers; only the resolver turns it into something playable. */
    sealed interface InLibrary extends JellyfinPlayable {

        /** The Jellyfin server whose library has it; may be null or blank. */
        String serverId();

        @Override
        default String kindLabel() {
            return "Jellyfin";
        }

        /** Without the resolver, the module is off. */
        @Override
        default String unroutableReason() {
            return "Jellyfin is switched off on this server";
        }
    }

    record Item(String serverId, String itemId, long resumeTicks) implements InLibrary {
        /** The same item without its resume point. */
        @Override
        public Item fromStart() {
            return resumeTicks == 0 ? this : new Item(serverId, itemId, 0);
        }
    }

    /**
     * A TV series. Which of its episodes plays is found out at play time ({@link JellyfinEpisodes}); {@code resumes}
     * says whether that episode goes on where the household stopped, or starts from its beginning.
     */
    record Series(String serverId, String seriesId, boolean resumes) implements InLibrary {

        public Series(String serverId, String seriesId) {
            this(serverId, seriesId, true);
        }

        /** The same episode as without this, from its beginning; not the series' first episode. */
        @Override
        public Series fromStart() {
            return resumes ? new Series(serverId, seriesId, false) : this;
        }
    }

    /** An open, controllable Jellyfin app on the device (spec §5.3 rung 1). Created at play time by a resolver. */
    record Session(String sessionId, String itemId, long startPositionTicks, String client) implements JellyfinPlayable {
        @Override
        public String kindLabel() {
            return "Jellyfin app";
        }

        @Override
        public String unroutableReason() {
            return "the open Jellyfin app cannot be controlled";
        }
    }

    /** Deferred VLC launch; credentials are resolved only when Play is pressed. */
    record Vlc(String itemId) implements JellyfinPlayable {
        @Override public String kindLabel() { return "Open in VLC (from beginning; no Jellyfin progress tracking)"; }

        @Override
        public String unroutableReason() {
            return "VLC cannot be opened on this device";
        }
    }

    /**
     * A device that opens Jellyfin's web client itself. Whether its session is open is found out only when Play is
     * pressed.
     */
    record Web(String itemId, long startPositionTicks) implements JellyfinPlayable {
        @Override
        public String kindLabel() {
            return "Jellyfin";
        }

        @Override
        public String unroutableReason() {
            return "Jellyfin cannot be opened on this device";
        }
    }

    /** A paired Android TV can open Jellyfin before a controllable session exists. */
    record App(String itemId, long startPositionTicks) implements JellyfinPlayable {
        @Override
        public String kindLabel() {
            return "Jellyfin app";
        }

        @Override
        public String unroutableReason() {
            return "the Jellyfin app cannot be started on this device";
        }
    }
}
