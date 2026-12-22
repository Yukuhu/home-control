package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.DeviceStatus;

import java.util.Map;

/** What the pages call a device's status and the app it shows. {@code core.AdapterNames} names its connections. */
final class DeviceLabels {

    private static final String HOME_SCREEN = "Home screen";

    /** Android TV names the app in front by its package. An app missing here only keeps that name on the page. */
    private static final Map<String, String> ANDROID_TV_APPS = Map.ofEntries(
            Map.entry("com.amazon.amazonvideo.livingroom", "Prime Video"),
            Map.entry("com.android.tv.settings", "Settings"),
            Map.entry("com.apple.atve.androidtv.appletv", "Apple TV"),
            Map.entry("com.dazn", "DAZN"),
            Map.entry("com.disney.disneyplus", "Disney+"),
            Map.entry("com.google.android.apps.mediashell", "Google Cast"),
            Map.entry("com.google.android.apps.tv.launcherx", HOME_SCREEN),
            Map.entry("com.google.android.leanbacklauncher", HOME_SCREEN),
            Map.entry("com.google.android.tvlauncher", HOME_SCREEN),
            Map.entry("com.google.android.youtube.tv", "YouTube"),
            Map.entry("com.google.android.youtube.tvmusic", "YouTube Music"),
            Map.entry("com.netflix.ninja", "Netflix"),
            Map.entry("com.plexapp.android", "Plex"),
            Map.entry("com.spotify.tv.android", "Spotify"),
            Map.entry("org.jellyfin.androidtv", "Jellyfin"),
            Map.entry("org.videolan.vlc", "VLC"),
            Map.entry("org.xbmc.kodi", "Kodi"));

    private DeviceLabels() {
    }

    static String status(DeviceStatus status) {
        return switch (status) {
            case CONNECTED -> "Connected";
            case CONNECTING -> "Connecting…";
            case DISCONNECTED -> "Offline";
            case UNPAIRED -> "Needs pairing again";
        };
    }

    /** The app in front, or null when the device reports none. */
    static String app(String currentApp) {
        return currentApp == null ? null : ANDROID_TV_APPS.getOrDefault(currentApp, currentApp);
    }
}
