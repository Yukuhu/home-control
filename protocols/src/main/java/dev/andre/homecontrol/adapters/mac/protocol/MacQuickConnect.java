package dev.andre.homecontrol.adapters.mac.protocol;

/**
 * A code the Mac's Jellyfin app shows, for Home Control to approve ({@code jellyfin.v1}); {@code id} is what the one
 * {@link MacQuickConnectResult} repeats. The code is a short-lived secret, so {@code toString} leaves it out.
 */
public record MacQuickConnect(long id, String code) {

    @Override
    public String toString() {
        return "MacQuickConnect[id=" + id + "]";
    }
}
