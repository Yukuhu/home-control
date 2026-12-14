package dev.andre.homecontrol.core.content;

import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/**
 * What a paired device's own Jellyfin app may get from Home Control (ADR 0011): where the Jellyfin server is and as
 * whom Home Control signs in, an approval of the app's Quick Connect code, and a link between the device and the app.
 * A Quick Connect code is a secret while it lasts: no implementation puts one in a log line, a reason or an exception.
 */
public interface JellyfinAccess {

    /** The id of the source whose items a device's own Jellyfin app plays. No I/O. */
    String sourceId();

    /** Where devices find Home Control's Jellyfin server, and as whom; empty when there is nothing to tell. No I/O. */
    Optional<Endpoint> endpoint();

    /**
     * Approves a Quick Connect code for Home Control's own Jellyfin user; blocks for at most {@code within}. The caller
     * has already checked that {@code code} is not blank.
     */
    Approval approveQuickConnect(String code, Duration within);

    /**
     * Makes the Jellyfin app {@code jellyfinDeviceId}, signed in as {@code userId}, the device's. The caller has already
     * checked that the three ids are not blank.
     */
    Link linkClient(String deviceId, String jellyfinDeviceId, String userId);

    /** Hears that the endpoint may have changed, on the thread that changed it, until closed. */
    Subscription subscribe(Runnable listener);

    /** The address devices use for the Jellyfin server, its id and the id of Home Control's Jellyfin user. */
    record Endpoint(URI serverUrl, String serverId, String userId) {
    }

    /** How an approval ended. */
    sealed interface Approval {

        /** Jellyfin approved the code. */
        record Approved() implements Approval {
        }

        /** The code was not approved; {@code reason} is a fixed English sentence for logs, never an exception's text. */
        record Refused(Refusal why, String reason) implements Approval {
        }
    }

    /** Why a code was not approved. */
    enum Refusal { NOT_SIGNED_IN, UNREACHABLE, EXPIRED, APPROVAL_UNSUPPORTED, FAILED }

    /** What linking did: made the link, found it made, or refused. */
    enum Link { LINKED, UNCHANGED, ANOTHER_USER, NOT_SIGNED_IN }

    /** Ends a subscription; closing it twice does nothing. */
    interface Subscription extends AutoCloseable {
        @Override
        void close();
    }
}
