package dev.andre.homecontrol.adapters.mac.protocol;

/**
 * Home Control's one answer to a {@link MacQuickConnect} ({@code jellyfin.v1}). A refusal carries a machine-readable
 * {@code reasonCode} and a {@code reason} for people; an approval carries neither.
 */
public record MacQuickConnectResult(long id, boolean ok, String reasonCode, String reason) {

    public static MacQuickConnectResult approved(long id) {
        return new MacQuickConnectResult(id, true, null, null);
    }

    public static MacQuickConnectResult refused(long id, String reasonCode, String reason) {
        return new MacQuickConnectResult(id, false, reasonCode, reason);
    }
}
