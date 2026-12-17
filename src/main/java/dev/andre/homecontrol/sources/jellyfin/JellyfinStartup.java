package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.Device;

import java.net.URI;
import java.util.Optional;

/**
 * What {@link JellyfinRouteExecutor}'s startup loop needs to know of a kind of device: the link that opens Jellyfin,
 * the app the device reports while Jellyfin is in front, whether the link goes even then, whether a wake or launch
 * still being sent at the time is given up, whether only the session the device linked counts as its own, and what
 * to say when Jellyfin is not ready in time, a lost connection included.
 */
enum JellyfinStartup {

    /** Android TV's Jellyfin app. */
    ANDROID_TV(
            // Remote v2 package launch, also used by androidtvremote2's send_launch_app_command.
            URI.create("market://launch?id=org.jellyfin.androidtv"), "org.jellyfin.androidtv") {
        @Override
        String neverConnected(Device device) {
            return device.name() + " did not connect; check that the Shield is reachable and paired";
        }

        /** A lost connection leaves the display and the stage to say why, as before the Mac. */
        @Override
        Optional<String> lostConnection(Device device) {
            return Optional.empty();
        }

        @Override
        String notReady(Device device) {
            return "Jellyfin did not become ready on " + device.name() + "; check that the app is installed, "
                    + "sign in on the TV, and link it under Setup → Jellyfin apps if needed";
        }

        @Override
        String timedOut(Device device, Stage stage) {
            return notReady(device) + " (waiting for " + stage.label() + ")";
        }
    },

    /** Jellyfin's web client on a paired Mac. */
    MAC(URI.create("mmc:jellyfin"), "jellyfin") {
        /** The link is also what starts the Mac's sign-in to Jellyfin, so it goes while Jellyfin is in front, too. */
        @Override
        boolean opensAtLeastOnce() {
            return true;
        }

        /** The Mac stops waiting for the play's answer 15 s after it asked, so a stalled send must not hold it. */
        @Override
        boolean cutsCommandsOffAtTheTime() {
            return true;
        }

        /** The Mac links its session as it signs in, and the link is what starts that sign-in. */
        @Override
        boolean countsOnlyItsLinkedSession() {
            return true;
        }

        @Override
        String neverConnected(Device device) {
            return device.name() + " did not connect; check that it is switched on and paired";
        }

        /** A Mac that is gone also reports its display off, which would otherwise read as a display that slept. */
        @Override
        Optional<String> lostConnection(Device device) {
            return Optional.of(device.name() + " lost its connection to Home Control");
        }

        @Override
        String notReady(Device device) {
            return "Jellyfin on " + device.name() + " was not ready in time. If it is still signing in or loading, "
                    + "try again in a moment.";
        }

        @Override
        String timedOut(Device device, Stage stage) {
            return switch (stage) {
                case FOREGROUND -> "Jellyfin did not open on " + device.name();
                case REMOTE_CONNECTION -> lostConnection(device).orElseThrow();
                default -> notReady(device);
            };
        }
    };

    private final URI link;
    private final String app;

    JellyfinStartup(URI link, String app) {
        this.link = link;
        this.app = app;
    }

    /** The link that opens Jellyfin on the device. */
    URI link() {
        return link;
    }

    /** The device's {@code currentApp} while Jellyfin is in front. */
    String app() {
        return app;
    }

    /**
     * Whether the link goes once even while Jellyfin is in front already. Either way it goes again while Jellyfin is
     * not in front.
     */
    boolean opensAtLeastOnce() {
        return false;
    }

    /**
     * Whether a wake or a launch still being sent when the time runs out is given up, so that the answer is not later
     * than the time. One that has not yet reached the connection is then never sent; one that has may still go.
     * Otherwise the loop waits for the send, as Android TV's always has.
     */
    boolean cutsCommandsOffAtTheTime() {
        return false;
    }

    /**
     * Whether only the session the device linked as its own counts as its session. Otherwise a session is matched by
     * the link, then the device's address, then its name, so another Jellyfin client there may count.
     */
    boolean countsOnlyItsLinkedSession() {
        return false;
    }

    /** Why the start failed when the device never connected in time. */
    abstract String neverConnected(Device device);

    /**
     * Why the start failed when the device connected and was not connected when the time ran out, if that comes before
     * its display and the stage; empty to let them say why.
     */
    abstract Optional<String> lostConnection(Device device);

    /** Why the start failed when the time ran out while asking Jellyfin for the device's session. */
    abstract String notReady(Device device);

    /** Why the start failed when the time ran out at {@code stage}, on a device that connected and is awake. */
    abstract String timedOut(Device device, Stage stage);

    /** What the startup loop waits for. */
    enum Stage {
        REMOTE_CONNECTION("remote connection"),
        WAKE("wake confirmation"),
        FOREGROUND("Jellyfin foreground app"),
        SESSION("controllable Jellyfin session");

        private final String label;

        Stage(String label) {
            this.label = label;
        }

        /** How logs and reasons name the stage. */
        String label() {
            return label;
        }
    }
}
