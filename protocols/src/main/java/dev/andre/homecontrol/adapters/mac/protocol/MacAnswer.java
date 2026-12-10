package dev.andre.homecontrol.adapters.mac.protocol;

/** Home Control's one answer to a {@link MacRequest}, as it goes on the wire. */
public sealed interface MacAnswer {

    long id();

    /**
     * {@code playResult}: played by {@code route} (such as {@code jellyfin-session}) in {@code service}, or not, with
     * {@code reasonCode} ({@code notPlayableHere}, {@code notFound}, {@code unreachable}, {@code failed}) and Home
     * Control's English {@code reason}.
     */
    record PlayResult(long id, boolean ok, String route, String service, String reasonCode, String reason)
            implements MacAnswer {
        public static PlayResult played(long id, String route, String service) {
            return new PlayResult(id, true, route, service, null, null);
        }

        public static PlayResult failed(long id, String reasonCode, String reason) {
            return new PlayResult(id, false, null, null, reasonCode, reason);
        }
    }

    /** {@code previewResult}: {@code playable} is {@code yes}, {@code no} or {@code maybe}. */
    record PreviewResult(long id, String playable, String route, String label) implements MacAnswer {
    }

    /** {@code refreshResult}: {@code reasonCode} is {@code notFound}, {@code unreachable} or {@code failed}. */
    record RefreshResult(long id, boolean ok, String reasonCode, String reason) implements MacAnswer {
        public static RefreshResult done(long id) {
            return new RefreshResult(id, true, null, null);
        }

        public static RefreshResult failed(long id, String reasonCode, String reason) {
            return new RefreshResult(id, false, reasonCode, reason);
        }
    }
}
